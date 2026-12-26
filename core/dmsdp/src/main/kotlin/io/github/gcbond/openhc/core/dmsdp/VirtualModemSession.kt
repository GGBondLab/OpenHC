// 移植自 LinkeZhang/OpenHC 39f0df4（GPL-3.0），已调整以适配本项目，详见 docs/THIRD_PARTY_NOTICES.md。
package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioDepacketizer
import io.github.gcbond.openhc.core.dmsdp.audio.AudioFraming
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.core.dmsdp.audio.MicCodec
import io.github.gcbond.openhc.core.dmsdp.audio.MicEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.MicSummary
import io.github.gcbond.openhc.core.dmsdp.audio.MicEvent
import io.github.gcbond.openhc.core.dmsdp.audio.MicPacketizer
import io.github.gcbond.openhc.core.dmsdp.audio.MicParameters
import io.github.gcbond.openhc.core.dmsdp.audio.MicStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase

/**
 * 虚拟 Modem 的通话音频数据会话（simple 流程）。手机打电话时把通话上下行音频当成两次数据会话发过来，
 * 车机是接收方（扬声器侧，手机 → 车机）和发送方（麦克风侧，车机 → 手机）。
 *
 * 服务声明（102）里用类型 256（麦克风）与 512（扬声器），**数据会话消息里换成 9 和 10**，与媒体音频
 * 「声明 4、会话 3」是同一套规律。
 *
 * 手机通过 SET_PARAMETER 触发通话下行（类型 10）和上行（类型 9）。
 * 下行由车机发起 SETUP，上行等手机在 SETUP 中指定 UDP 收包端口。
 *
 * 本类只负责把这两条会话接住并让它们建起来：通话音频的实际编解码与放音/采集由调用方按事件接走。
 * 格式不对只出诊断、不回应、不抛异常（与媒体音频一致：声音的问题不能连累设备会话和投屏）。
 */
internal class VirtualModemSession(
    private val cipher: AesCtr,
    private val random: java.security.SecureRandom,
    /** 手机的 IPv4：通话上行的声音直接发到它在 SETUP 里给的收端端口。 */
    private val phoneIp: String,
    /** 通话下行的音频出口（与媒体扬声器同一个出口，靠 route=CALL 走通话音轨）。 */
    private val listener: AudioStreamListener,
    /** 通话上行的采集出口（与媒体麦克风同一个出口，靠 MicEvent.Started 开采集）。 */
    private val micListener: MicStreamListener,
    /** 在加密的控制连接上发一条文本消息。 */
    private val sendText: (ByteArray, DmsdpSession.Outputs) -> Unit,
    /** 取一个本机请求的 CSeq（与保活、扬声器/麦克风 SETUP 共用计数器，不会撞号）。 */
    private val nextCSeq: () -> Int,
) {
    private enum class State { NEGOTIATING, SETTING_UP, LISTENING, STREAMING }

    private inner class Stream(val serviceId: String, val serviceType: String, val sessionId: String) {
        var state = State.NEGOTIATING
        var serverPort = 0
        var setupCSeq: String? = null
        var optionsCSeq: String? = null

        /** 手机在 `AudioParameter` 里给的采样参数原文（虚拟 Modem 的触发消息里没有 `ParaAudio`）。 */
        var audioParameter: String = DEFAULT_AUDIO_PARAMETER

        /** 通话下行（手机 → 车机）的拆包器：与媒体音频同一套（`AB ‖ BE16 长度 ‖ IV16 ‖ AES-CTR 密文 → RTP`）。 */
        var downlink: Downlink? = null

        val speakerInfo by lazy {
            AudioStreamInfo(
                dataSessionId = sessionId,
                sampleRate = 48_000,
                channels = 2,
                bitsPerSample = 16,
                requestedCodec = null,
                codec = AudioCodec.AAC,
                transport = AudioTransport.UDP,
                parameters = "",
                virtualModem = true,
            )
        }

        /** 通话上行（车机 → 手机）：手机在 SETUP 的 `Transport` 里给的收端端口（`client_port`）。 */
        var clientPort = 0
        var callConfirmed = false

        /** 通话上行的打包器：与媒体麦克风同一套（`AB ‖ BE16 长度 ‖ IV16 ‖ AES-CTR 密文` 包 RTP）。 */
        var uplink: MicPacketizer? = null

        /** 上行已送出多少个采样帧（算 RTP 时间戳用）。 */
        var uplinkSamples = 0L

        /** 上行第一个采样的 90kHz 时间戳。 */
        var uplinkBase = 0L

        /** 上行参数（手机要的采样率/声道；编码固定按 PCM 送，见 [sendMicOptions] 的 `Codec`）。 */
        var uplinkParameters: MicParameters? = null

        /** 上行已送出的包数（只用于日志）。 */
        var uplinkPackets = 0L

        /** 「没有收端端口」已经记过一次。 */
        var uplinkPortNoted = false

        /** 「还没开始推流」已经记过一次。 */
        var uplinkStateNoted = false
    }

    /**
     * 通话下行的一条数据流：UDP 每个数据报是一个完整帧，直接喂给 [AudioDepacketizer]。
     * 解出的包统一标成 [AudioRoute.CALL]，由播放端放进通话音轨。
     */
    private inner class Downlink(private val stream: Stream) : AudioDepacketizer.Output {
        val depacketizer = AudioDepacketizer(cipher, stream.speakerInfo, this)
        var finished = false
        var broken = false
        var received = 0L
        var packets = 0L

        fun feed(data: ByteArray, offset: Int, length: Int) {
            if (finished || broken) return
            try {
                received += length
                depacketizer.feed(data, offset, length)
            } catch (e: RuntimeException) {
                broken = true
                note("通话下行拆包出错（${e.javaClass.simpleName}），之后不再拆包")
            }
        }

        fun finish() {
            if (finished) return
            finished = true
            if (!broken) try {
                depacketizer.finish()
            } catch (e: RuntimeException) {
                broken = true
            }
            try {
                listener.onAudioEvent(AudioEvent.PeerClosed(stream.speakerInfo, received))
            } catch (_: RuntimeException) {
                note("通话播放器结束通知失败")
            }
        }

        override fun onFraming(framing: AudioFraming) {
            note("通话下行识别出分帧：${framing}（载荷 ${framing.payloadCodec.label}）")
        }

        override fun onUnknown(reason: String, head: ByteArray) {
            note("通话下行认不出分帧：$reason")
        }

        override fun onPacket(packet: AudioPacket) {
            packet.route = AudioRoute.CALL
            packets++
            if (packets == 1L) {
                note("通话下行第一包：${packet.length} 字节，编码 ${packet.codec.label}，序号 ${packet.sequence}")
            }
            try {
                listener.onAudioPacket(packet)
            } catch (e: RuntimeException) {
                note("通话下行交给播放端出错：${e.javaClass.simpleName}")
            }
        }

        override fun onNote(message: String) {
            note("通话下行：$message")
        }
    }

    private var speaker: Stream? = null
    private var mic: Stream? = null
    private var activeBeforeMic = false
    private var uplinkDisabled = false

    /** 504 不带会话号。ACTIVE 只认领当前或随后第一条上行，不能用旧通话的 IDLE 关掉替换后的新上行。 */
    fun onCallPhase(phase: PhoneCallPhase, out: DmsdpSession.Outputs) {
        val stream = mic
        activeBeforeMic = phase == PhoneCallPhase.ACTIVE && stream == null
        if (stream == null) return
        when (phase) {
            PhoneCallPhase.ACTIVE -> stream.callConfirmed = true
            PhoneCallPhase.IDLE -> if (stream.callConfirmed) endMic(out, "手机已挂断")
            PhoneCallPhase.RINGING -> Unit
        }
    }

    fun controlLost(out: DmsdpSession.Outputs) {
        uplinkDisabled = true
        endMic(out, "控制连接失联")
    }

    private fun endMic(out: DmsdpSession.Outputs, reason: String) {
        val stream = mic ?: return
        mic = null
        stopMicCapture(stream)
        out.add(DmsdpAction.CloseVirtualModemMic)
        out.event(DmsdpEvent.VirtualModemSessionTornDown(stream.sessionId, reason))
    }

    /** 通话上行正在推流（有会话、手机连上了、有收端端口）：此时 [DmsdpSession.sendMicAudio] 的声音走这里。 */
    val uplinkStreaming: Boolean
        get() = mic?.let { it.state == State.STREAMING && it.clientPort != 0 } == true

    /** 本机发出、还没收到应答的 SETUP：CSeq 文本 → 会话。 */
    private val setups = HashMap<String, Stream>()

    private var out: DmsdpSession.Outputs? = null

    /** 这条加密的文本消息归不归虚拟 Modem 管：请求看 ServiceID，响应看 CSeq 是不是本机发出的 SETUP。 */
    fun accepts(message: DmsdpMessage): Boolean = if (message.isResponse) {
        message.header(CSEQ)?.let { it in setups || it == mic?.optionsCSeq } == true
    } else {
        val id = message.header(SERVICE_ID)
        id == DmsdpConfig.VIRMODEM_SPEAKER_SERVICE_ID || id == DmsdpConfig.VIRMODEM_MIC_SERVICE_ID
    }

    fun onMessage(message: DmsdpMessage, nowMillis: Long, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            if (message.isResponse) onSetupAnswer(message) else onRequest(message)
        } finally {
            this.out = null
        }
    }

    /** 数据端口开好了（回应 [DmsdpAction.OpenVirtualModemSpeakers]）：发 SETUP。 */
    fun speakersReady(port: Int, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            val stream = speaker
            if (stream == null || stream.state != State.SETTING_UP) {
                note("虚拟 Modem 扬声器端口开好时已经没有等它的 SETUP，关掉")
                out.add(DmsdpAction.CloseVirtualModemSpeakers)
                return
            }
            stream.serverPort = port
            stream.state = State.LISTENING
            sendSetup(stream)
        } finally {
            this.out = null
        }
    }

    /** 数据端口开不了：不发 SETUP，结束这次会话（手机等不到会自己拆掉）。 */
    fun speakersFailed(reason: String, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            note("开不了虚拟 Modem 扬声器数据端口，没发 SETUP：$reason")
            speaker = null
            out.add(DmsdpAction.CloseVirtualModemSpeakers)
        } finally {
            this.out = null
        }
    }

    /**
     * 麦克风数据端口开好了（回应 [DmsdpAction.OpenVirtualModemMic]）。
     * 麦克风方向车机是**发送方**、手机是接收方，流程与媒体麦克风一致（见 [MicSession]）：
     * 手机触发 OPTIONS（已回 200）→ 车机发 OPTIONS 能力协商 → 手机发 SETUP（带它的 client_port）→
     * 车机回 200 带 server_port。实测直接发 SETUP 手机不认（等待超时）。
     */
    fun micReady(port: Int, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            val stream = mic
            if (stream == null || stream.state != State.SETTING_UP) {
                note("虚拟 Modem 麦克风端口开好时已经没有等它的会话，关掉")
                out.add(DmsdpAction.CloseVirtualModemMic)
                return
            }
            stream.serverPort = port
            sendMicOptions(stream)
        } finally {
            this.out = null
        }
    }

    /** 麦克风方向的能力协商（OPTIONS）：头部与媒体麦克风一致，`Codec` 是压缩标志（PCM 写 0）。 */
    private fun sendMicOptions(stream: Stream) {
        val target = out ?: return
        val cseq = nextCSeq()
        stream.optionsCSeq = cseq.toString()
        sendText(
            DmsdpMessage.encode(
                "OPTIONS * ${DmsdpMessage.VERSION}",
                listOf(
                    SERVICE_ID to stream.serviceId,
                    SERVICE_TYPE to stream.serviceType,
                    DATA_SESSION_ID to stream.sessionId,
                    CSEQ to cseq.toString(),
                    "CryptoVer" to "1",
                    "CryptoAbility" to "222",
                    "CryptoAlg" to "aes128-ctr",
                    "Fillp" to "0",
                    SIMPLE to "1",
                    // 这一头用的是 compressedFlag 编号（1=压缩/AAC、0=PCM），与 AudioParameter 的 paraValue 不同。
                    "Codec" to micParameters(stream).codec.compressedFlag.toString(),
                ),
            ),
            target,
        )
    }

    /** 手机发来虚拟 Modem 麦克风的 SETUP（它的 client_port）：车机回 200 带上自己的数据端口。 */
    private fun onMicSetup(message: DmsdpMessage) {
        val cseq = message.header(CSEQ)?.takeIf { CSEQ_PATTERN.matches(it) } ?: return
        val stream = mic ?: return note("没有虚拟 Modem 麦克风会话时收到 SETUP，没有应答")
        if (stream.serverPort == 0) {
            note("虚拟 Modem 麦克风的数据端口还没开好，没有应答 SETUP")
            return
        }
        if (message.header(SERVICE_TYPE)?.let { it != stream.serviceType } == true ||
            message.header(SERVICE_ID) != stream.serviceId ||
            message.header(DATA_SESSION_ID)?.let { it != stream.sessionId } == true) return
        val port = parseClientPort(message.header(TRANSPORT))
            ?: return note("通话上行没有有效收端端口，不启动采集")
        stream.clientPort = port
        replySetup(stream, cseq, stream.serverPort)
        // 上行的 UDP 端口是车机 bind 出来的，手机不会先发包，所以这里就得开始送声音。
        this.out?.let { startUplink(stream, it) }
    }

    /** 从 `Transport: RTP/AVP/UDP;unicast;client_port=P--1` 里取 P（第二个是 RTCP 口，忽略）。 */
    private fun parseClientPort(transport: String?): Int? {
        val parts = transport?.split(';')?.map { it.trim() } ?: return null
        if (!parts.first().equals("RTP/AVP/UDP", ignoreCase = true)) return null
        val parameter = parts.singleOrNull { it.startsWith("client_port=", ignoreCase = true) } ?: return null
        return parameter.substringAfter('=').substringBefore('-').toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun replySetup(stream: Stream, cseq: String, serverPort: Int) {
        val target = out ?: return
        sendText(
            DmsdpMessage.encode(
                STATUS_OK,
                listOf(
                    SERVICE_ID to stream.serviceId,
                    SERVICE_TYPE to stream.serviceType,
                    DATA_SESSION_ID to stream.sessionId,
                    CSEQ to cseq,
                    "Transport" to "RTP/AVP/UDP;unicast;server_port=$serverPort--1",
                ),
            ),
            target,
        )
    }

    /** 麦克风数据端口开不了：不回 SETUP 的 200，结束这次会话。 */
    fun micFailed(reason: String, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            note("开不了虚拟 Modem 麦克风数据端口，没回 SETUP：$reason")
            mic = null
            out.add(DmsdpAction.CloseVirtualModemMic)
        } finally {
            this.out = null
        }
    }

    /** 手机连上了虚拟 Modem 扬声器数据端口（手机推流过来）。 */
    fun speakerConnected(out: DmsdpSession.Outputs) {
        this.out = out
        try {
            val stream = speaker ?: return note("没有虚拟 Modem 扬声器会话时手机连上了数据端口，忽略")
            if (stream.downlink != null) return
            stream.state = State.STREAMING
            stream.downlink = Downlink(stream)
            out.event(DmsdpEvent.VirtualModemSessionEstablished(stream.sessionId, stream.serviceType))
        } finally {
            this.out = null
        }
    }

    /**
     * 通话下行的一个 UDP 数据报（手机推来的通话声音）。
     * 与媒体音频一样：声音的问题不能连累设备会话，格式不对只出诊断。
     */
    fun feedSpeaker(data: ByteArray, offset: Int, length: Int, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            val link = speaker?.downlink ?: return
            link.feed(data, offset, length)
        } finally {
            this.out = null
        }
    }

    /** 只在收到有效的手机 UDP 端口后开始采集。 */
    private fun startUplink(stream: Stream, out: DmsdpSession.Outputs) {
        if (stream.clientPort == 0 || stream.uplink != null) return
        stream.state = State.STREAMING
        stream.uplink = MicPacketizer(cipher, random)
        stream.uplinkSamples = 0
        stream.uplinkBase = System.nanoTime() / 100_000
        out.event(DmsdpEvent.VirtualModemSessionEstablished(stream.sessionId, stream.serviceType))
        val parameters = micParameters(stream)
        stream.uplinkParameters = parameters
        try {
            micListener.onMicEvent(MicEvent.Started(parameters))
        } catch (e: RuntimeException) {
            note("通知麦克风开始采集出错：${e.javaClass.simpleName}")
        }
        note("通话上行开始：手机收端端口 ${stream.clientPort}，$parameters")
    }

    /**
     * 从手机的 `AudioParameter`（`SampleRate=48000;Format=16;ChannelNum=2;Codec=0`）解析上行参数。
     *
     * **`Codec` 用的是 `paraValue` 编号：0 是 AAC、1 是 PCM**（与车机 OPTIONS 头里的
     * `compressedFlag` 不是一套，那边 1 才表示压缩）。手机实测给的是 `Codec=0`，也就是 **AAC**；
     * 早先这里硬编码成 PCM，手机按 AAC 解裸 PCM 数据，所以对方一直听不到声音。
     */
    private fun micParameters(stream: Stream): MicParameters =
        MicParameters.parse(stream.sessionId, stream.audioParameter)
            ?: MicParameters(
                dataSessionId = stream.sessionId,
                sampleRate = 48_000,
                channels = 2,
                bitsPerSample = 16,
                codec = MicCodec.AAC,
                parameters = stream.audioParameter.take(200),
            )

    /**
     * 送一块车机麦克风的声音（通话上行）：打成 RTP 帧，经虚拟 Modem 麦克风的 UDP socket 发到手机的收端端口。
     * 会话没建立、手机没给端口时丢掉并计数。
     */
    fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long, out: DmsdpSession.Outputs) {
        this.out = out
        try {
            val stream = mic ?: return
            if (stream.state != State.STREAMING) {
                if (!stream.uplinkStateNoted) {
                    stream.uplinkStateNoted = true
                    note("通话上行还没开始推流（state=${stream.state}），声音暂时丢掉")
                }
                return
            }
            val packetizer = stream.uplink ?: return
            val port = stream.clientPort
            if (port == 0) {
                if (!stream.uplinkPortNoted) {
                    stream.uplinkPortNoted = true
                    note("通话上行没有手机的收端端口，声音丢掉（之后同类不再记）")
                }
                return
            }
            val parameters = stream.uplinkParameters ?: micParameters(stream).also { stream.uplinkParameters = it }
            val timestamp = stream.uplinkBase + stream.uplinkSamples * 90_000L / parameters.sampleRate
            var sent = 0
            when (parameters.codec) {
                MicCodec.AAC -> {
                    // 一个 AAC 帧（带 ADTS 头）一个包，时间戳按 1024 采样推进。
                    if (length !in 1..MicPacketizer.MAX_AAC_FRAME) return
                    out.add(DmsdpAction.SendVirtualModemMic(phoneIp, port, packetizer.aac(data, offset, length, timestamp)))
                    stream.uplinkSamples += AAC_FRAME_SAMPLES
                    sent = 1
                }
                MicCodec.PCM -> {
                    val frameBytes = parameters.frameBytes
                    val usable = length - length % frameBytes
                    if (usable <= 0) return
                    val chunk = MicPacketizer.MAX_PCM_BUFFER - MicPacketizer.MAX_PCM_BUFFER % frameBytes
                    var at = 0
                    while (at < usable) {
                        val n = minOf(chunk, usable - at)
                        val ts = stream.uplinkBase + stream.uplinkSamples * 90_000L / parameters.sampleRate
                        for (frame in packetizer.pcm(data, offset + at, n, ts)) {
                            out.add(DmsdpAction.SendVirtualModemMic(phoneIp, port, frame))
                            sent++
                        }
                        stream.uplinkSamples += (n / frameBytes).toLong()
                        at += n
                    }
                }
            }
            stream.uplinkPackets += sent
            if (stream.uplinkPackets <= 3 || stream.uplinkPackets % 200 == 0L) {
                note("通话上行已送出 ${stream.uplinkPackets} 个包（${parameters.codec.label}，每块 $length 字节 → $sent 包，${parameters.sampleRate}Hz/${parameters.channels}声道）")
            }
        } finally {
            this.out = null
        }
    }

    fun speakerClosed(out: DmsdpSession.Outputs) {
        this.out = out
        try {
            speaker?.let {
                note("虚拟 Modem 扬声器数据连接断了")
                it.downlink?.finish()
            }
            speaker = null
        } finally {
            this.out = null
        }
    }

    fun micClosed(out: DmsdpSession.Outputs) {
        this.out = out
        try {
            mic?.let {
                note("虚拟 Modem 麦克风数据连接断了")
                stopMicCapture(it)
            }
            mic = null
        } finally {
            this.out = null
        }
    }

    /** 通知麦克风停止采集（虚拟 Modem 的上行会话结束）。 */
    private fun stopMicCapture(stream: Stream) {
        val parameters = stream.uplinkParameters ?: return
        stream.uplinkParameters = null
        stream.uplink = null
        try {
            micListener.onMicEvent(MicEvent.Stopped(parameters, MicEndReason.PEER_CLOSED, summaryOf(stream)))
        } catch (e: RuntimeException) {
            note("通知麦克风停止采集出错：${e.javaClass.simpleName}")
        }
    }

    private fun summaryOf(stream: Stream): MicSummary = MicSummary(
        dataSessionId = stream.sessionId,
        serverPort = stream.serverPort,
        connected = stream.state == State.STREAMING,
        packets = stream.uplinkPackets,
        bytes = 0,
        audioMillis = 0,
        dropped = 0,
    )

    /** 整个设备会话结束。 */
    fun close(out: DmsdpSession.Outputs) {
        this.out = out
        try {
            speaker?.downlink?.finish()
            speaker = null
            mic?.let { stopMicCapture(it) }
            mic = null
            setups.clear()
        } finally {
            this.out = null
        }
    }

    // ---------------- 请求 ----------------

    private fun onRequest(message: DmsdpMessage) {
        // 麦克风方向手机发 SETUP（它的 client_port），车机回 200 带自己的端口。
        if (message.method == SETUP) {
            onMicSetup(message)
            return
        }
        // 手机拆除时可能直接发 TEARDOWN / CLOSE 请求，而不是带触发字段的 SET_PARAMETER。
        if (message.method == TEARDOWN || message.method == CLOSE) {
            onTeardown(message)
            return
        }
        if (message.method != SET_PARAMETER) {
            note("虚拟 Modem 收到未实现的请求，没有应答")
            return
        }
        val trigger = triggerMethod(message)
        when {
            trigger.equals(TRIGGER_OPTIONS, ignoreCase = true) -> onTriggerOptions(message)
            trigger.equals(TRIGGER_TEARDOWN, ignoreCase = true) || trigger.equals(TRIGGER_CLOSE, ignoreCase = true) ->
                onTeardown(message)
            trigger != null -> note("手机触发了没实现的虚拟 Modem 操作，没有应答")
            // 手机在会话建好后发新的采样参数（AudioParameter），只需回 200。
            message.header(AUDIO_PARAMETER) != null -> onAudioParameter(message)
            else -> note("虚拟 Modem 的 SET_PARAMETER 没有触发字段，没有应答")
        }
    }

    private fun onTriggerOptions(message: DmsdpMessage) {
        val cseq = message.header(CSEQ)?.takeIf { CSEQ_PATTERN.matches(it) } ?: return note("虚拟 Modem 触发消息的 CSeq 不可用")
        val sessionId = message.header(DATA_SESSION_ID)?.takeIf { SESSION_PATTERN.matches(it) }
            ?: return note("虚拟 Modem 触发消息的 DataSessionID 不可用")
        val serviceId = message.header(SERVICE_ID) ?: return
        val serviceType = message.header(SERVICE_TYPE) ?: return
        val isSpeaker = serviceId == DmsdpConfig.VIRMODEM_SPEAKER_SERVICE_ID
        if (!isSpeaker && uplinkDisabled) return
        val expected = if (isSpeaker) "10" else "9"
        if (serviceType != expected) return
        if (message.header(SIMPLE) != "1") {
            note("手机要求非 simple 的虚拟 Modem 流程，没有实现，没有应答")
            return
        }
        // 先回 200，手机在这一步只等它。
        reply(serviceId, serviceType, sessionId, cseq)
        val target = out ?: return
        val existing = if (isSpeaker) speaker else mic
        if (existing != null && existing.sessionId == sessionId) {
            note("手机重复触发同一个虚拟 Modem 会话，已回 200")
            return
        }
        val stream = Stream(serviceId, serviceType, sessionId)
        (message.header(AUDIO_PARAMETER) ?: message.header("ParaAudio"))?.let { stream.audioParameter = it.take(200) }
        stream.state = State.SETTING_UP
        if (isSpeaker) {
            speaker?.let {
                it.downlink?.finish()
                it.setupCSeq?.let(setups::remove)
            }
            speaker = stream
            // 用新请求标记通话开始，不能用首个 UDP 包判断，挂断后还可能收到迟到的包。
            try {
                listener.onAudioEvent(AudioEvent.Requested(stream.speakerInfo))
            } catch (_: RuntimeException) {
                note("通话播放器请求通知失败")
            }
            target.event(DmsdpEvent.VirtualModemSessionRequested(sessionId, serviceType))
            // 扬声器：车机开监听，手机连进来推流（与媒体扬声器同一条路）。
            target.add(DmsdpAction.OpenVirtualModemSpeakers)
        } else {
            mic?.let { stopMicCapture(it) }
            stream.callConfirmed = activeBeforeMic
            activeBeforeMic = false
            mic = stream
            target.event(DmsdpEvent.VirtualModemSessionRequested(sessionId, serviceType))
            target.add(DmsdpAction.OpenVirtualModemMic)
        }
    }

    /** 不带触发字段、只带 AudioParameter 的参数更新：回 200（与媒体扬声器一致，手机在这一步只等应答）。 */
    private fun onAudioParameter(message: DmsdpMessage) {
        val cseq = message.header(CSEQ)?.takeIf { CSEQ_PATTERN.matches(it) } ?: return
        val serviceId = message.header(SERVICE_ID) ?: return
        val serviceType = message.header(SERVICE_TYPE) ?: return
        val sessionId = message.header(DATA_SESSION_ID)?.takeIf { SESSION_PATTERN.matches(it) } ?: "0"
        reply(serviceId, serviceType, sessionId, cseq)
        val parameter = message.header(AUDIO_PARAMETER)
        // 记到对应的会话上：拆包器的采样参数从这里取。
        for (stream in listOfNotNull(speaker, mic)) {
            if (stream.serviceId == serviceId && parameter != null) stream.audioParameter = parameter.take(200)
        }
        note("已应答通话音频参数")
    }

    private fun onTeardown(message: DmsdpMessage) {
        val cseq = message.header(CSEQ)?.takeIf { CSEQ_PATTERN.matches(it) } ?: return
        val serviceId = message.header(SERVICE_ID) ?: return
        val active = if (serviceId == DmsdpConfig.VIRMODEM_SPEAKER_SERVICE_ID) speaker else mic
        // 兼容省略会话号的拆除请求。明确给了错误的号或服务类型时，不能当作当前会话的请求。
        val sessionId = message.header(DATA_SESSION_ID) ?: active?.sessionId ?: return
        val serviceType = message.header(SERVICE_TYPE) ?: active?.serviceType ?: return
        if (!SESSION_PATTERN.matches(sessionId) || (active != null && serviceType != active.serviceType)) return
        reply(serviceId, serviceType, sessionId, cseq)
        val target = out ?: return
        if (serviceId == DmsdpConfig.VIRMODEM_SPEAKER_SERVICE_ID) {
            if (speaker?.sessionId == sessionId) {
                speaker?.downlink?.finish()
                speaker?.setupCSeq?.let(setups::remove)
                speaker = null
                target.add(DmsdpAction.CloseVirtualModemSpeakers)
                target.event(DmsdpEvent.VirtualModemSessionTornDown(sessionId, "手机拆除"))
            }
        } else if (mic?.sessionId == sessionId) {
            endMic(target, "手机拆除")
        }
    }

    private fun onSetupAnswer(message: DmsdpMessage) {
        val cseq = message.header(CSEQ) ?: return
        val stream = setups.remove(cseq) ?: return
        if (message.statusCode == STATUS_CODE_OK) {
            if (stream.state != State.STREAMING) stream.state = State.LISTENING
        } else if (stream === speaker) {
            note("手机没有接受通话下行 SETUP")
            stream.downlink?.finish()
            speaker = null
            out?.add(DmsdpAction.CloseVirtualModemSpeakers)
        }
    }

    // ---------------- 发送 ----------------

    private fun sendSetup(stream: Stream) {
        val target = out ?: return
        val cseq = nextCSeq()
        setups[cseq.toString()] = stream
        stream.setupCSeq = cseq.toString()
        sendText(setupMessage(stream.serviceId, stream.serviceType, stream.sessionId, cseq, stream.serverPort), target)
    }

    private fun reply(serviceId: String, serviceType: String, sessionId: String, cseq: String) {
        val target = out ?: return
        sendText(
            DmsdpMessage.encode(
                STATUS_OK,
                listOf(
                    SERVICE_ID to serviceId,
                    SERVICE_TYPE to serviceType,
                    DATA_SESSION_ID to sessionId,
                    CSEQ to cseq,
                ),
            ),
            target,
        )
    }

    private fun note(message: String) {
        out?.event(DmsdpEvent.AudioNote("虚拟 Modem：$message"))
    }

    internal companion object {
        const val SET_PARAMETER = "SET_PARAMETER"
        const val SETUP = "SETUP"
        const val TEARDOWN = "TEARDOWN"
        const val CLOSE = "CLOSE"
        const val CSEQ = "CSeq"
        const val SERVICE_ID = "ServiceID"
        const val SERVICE_TYPE = "ServiceType"
        const val DATA_SESSION_ID = "DataSessionID"
        const val SIMPLE = "Simple"
        const val AUDIO_PARAMETER = "AudioParameter"
        const val TRANSPORT = "Transport"

        /** AAC-LC 一帧的采样数（1024），算 RTP 时间戳用。 */
        const val AAC_FRAME_SAMPLES = 1024L
        const val TRIGGER_OPTIONS = "OPTIONS"
        const val TRIGGER_TEARDOWN = "TEARDOWN"
        const val TRIGGER_CLOSE = "CLOSE"
        const val STATUS_OK = "DMSDP/1.0 200 OK"
        const val STATUS_CODE_OK = 200

        /** 数据会话消息里虚拟 Modem 扬声器的服务类型（声明是 512，会话是 10）。 */
        const val SESSION_TYPE_VIRMODEM_SPEAKER = 10

        /** 数据会话消息里虚拟 Modem 麦克风的服务类型（声明是 256，会话是 9）。 */
        const val SESSION_TYPE_VIRMODEM_MIC = 9

        /** 手机没给 `AudioParameter` 时用的通话音频参数（虚拟 Modem 实测就是这个）。 */
        const val DEFAULT_AUDIO_PARAMETER = "SampleRate=48000;Format=16;ChannelNum=2;Codec=0"

        private val CSEQ_PATTERN = Regex("[0-9]{1,9}")
        private val SESSION_PATTERN = Regex("-?[0-9]{1,19}")
        private const val TRIGGER_FIELD = "msdp_trigger_method"

        /**
         * 车机发起通话下行（扬声器侧）的 SETUP。头部与媒体扬声器完全一致：车机是接收方，
         * 用 `client_port` 告诉手机「连我这个端口」（`P--1`，第二个口是 RTCP，必须写 -1），
         */
        fun setupMessage(serviceId: String, serviceType: String, sessionId: String, cseq: Int, port: Int): ByteArray =
            DmsdpMessage.encode(
                "SETUP * ${DmsdpMessage.VERSION}",
                listOf(
                    SERVICE_ID to serviceId,
                    SERVICE_TYPE to serviceType,
                    DATA_SESSION_ID to sessionId,
                    CSEQ to cseq.toString(),
                    SIMPLE to "1",
                    "CryptoVer" to "1",
                    "CryptoAbility" to "222",
                    "CryptoAlg" to "aes128-ctr",
                    // 走 UDP（与设备会话一致）：带 `TCP: 1` 会让手机去建 TCP 数据会话，实测报 -99/-100005 建不起来。
                    "Fillp" to "0",
                    // 手机按 AAC-LC 发（实测每帧 853 字节、约 21ms），写 1 让它按压缩编码发；
                    // 写 0（PCM）时手机仍按自己的编码发，车机按 PCM 解读会得到噪声。
                    "Codec" to "1",
                    "Transport" to "RTP/AVP/UDP;unicast;client_port=$port--1",
                ),
            )

        /** 对手机 SETUP 的 200：带上车机的数据端口（RTCP 口写 -1，不建）。 */
        fun setupReplyMessage(
            serviceId: String,
            serviceType: String,
            sessionId: String,
            cseq: String,
            serverPort: Int,
        ): ByteArray = DmsdpMessage.encode(
            STATUS_OK,
            listOf(
                SERVICE_ID to serviceId,
                SERVICE_TYPE to serviceType,
                DATA_SESSION_ID to sessionId,
                CSEQ to cseq,
                "Transport" to "RTP/AVP/UDP;unicast;server_port=$serverPort--1",
            ),
        )

        /** 正文里 `msdp_trigger_method: 值` 这一行的值（名字不分大小写）；正文没有时也看同名头部。 */
        fun triggerMethod(message: DmsdpMessage): String? {
            if (message.bodySize > 0) {
                for (line in String(message.body, Charsets.ISO_8859_1).split('\n')) {
                    val colon = line.indexOf(':')
                    if (colon > 0 && line.substring(0, colon).trim().equals(TRIGGER_FIELD, ignoreCase = true)) {
                        return line.substring(colon + 1).trim()
                    }
                }
            }
            return message.header(TRIGGER_FIELD)
        }
    }
}

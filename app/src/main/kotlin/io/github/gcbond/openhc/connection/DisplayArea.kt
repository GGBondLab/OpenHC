package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.content.Context
import io.github.gcbond.openhc.core.dmsdp.IndependentArea
import io.github.gcbond.openhc.mirror.mirrorVideoArea
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 投屏画面区域：「全屏显示」开时是整块屏幕；关时保留系统底部导航栏，画面让出它的位置（比如车机装了常驻
 * 悬浮底栏，全屏时会被它挡住）。声明给手机的屏幕尺寸必须和画面区域一致，手机才按它编码、不拉伸。
 *
 * 有的车机还会把屏幕的一部分留给系统（侧边栏等），应用窗口根本拿不到那一块：只看整屏尺寸会把画布声明得比
 * 投屏视图宽，手机按 16:9 编码，画面放进更窄的视图里就上下留黑边。所以：
 * - 首页一拿到 Activity 窗口大小就记下来（[onWindowArea]；沉浸式投屏时投屏视图就是这块窗口），
 *   第一次连接就能按它声明；
 * - 投屏视图每次布局好也把实际大小记下来（[onProjectionArea]），作为实测纠正。
 * 声明的最终取值见 [DisplayPlan.usableScreen]。
 */
internal object DisplayArea {
    /**
     * 这次连接开始时用的全屏设置。投屏页按它藏栏，保证画面区域和这次声明给手机的尺寸一致：
     * 连接中途改设置不影响本次（手机中途不理会尺寸变化）。
     */
    @Volatile
    var activeFullScreen: Boolean = true

    /** 旧系统的悬浮窗从屏幕顶部开始布局，单独记下顶栏需要避开的高度。 */
    @Volatile
    var measuredStatusBarHeight: Int? = null

    @Volatile
    var measuredCutoutTop: Int = 0

    /** 实测的底部导航栏高度（像素，不管它此刻显不显示）；0 表示还没测到。由界面拿到窗口插入量时记下。 */
    @Volatile
    var measuredNavigationBarHeight: Int = 0

    /** 这次连接声明给手机的画布（像素），只用来和实测的投屏区域对照、打日志。 */
    @Volatile
    var declaredWidth: Int = 0

    @Volatile
    var declaredHeight: Int = 0

    /**
     * 投屏页正在前台（投屏视图挂上了窗口）：沉浸式布局下内容区已经是整块窗口，这时不能再按「内容区 + 系统栏」
     * 反推窗口大小（安卓 11 以下没有窗口大小接口，见 [io.github.gcbond.openhc.MainActivity]）。
     */
    @Volatile
    var projectionVisible: Boolean = false

    /** 有线和无线取相同的悬浮窗内容区。手机不支持镜像而回到普通桌面时仍用原画布。 */
    fun forConnection(context: Context, settings: AppSettings, fullScreen: Boolean, mirror: Boolean) =
        DisplayPlan.resolve(
            screenFor(context, fullScreen), ResolutionChoice.Auto, settings.fps,
            settings.uiScalePercent, settings.resolutionPercent,
            independentScreen = if (mirror) mirrorVideoArea(context, fullScreen).let { IndependentArea(it.width, it.height) } else null,
        )

    /** 声明用的屏幕参数：优先用实测的投屏区域或 Activity 窗口，见 [DisplayPlan.usableScreen]。 */
    fun screenFor(context: Context, fullScreen: Boolean): ScreenSpec {
        val settings = AppSettings(context)
        val measured = settings.projectionArea?.let { ProjectionArea.parse(it) }
        val window = settings.windowArea?.let { WindowArea.parse(it) }
        return DisplayPlan.usableScreen(
            screen = DeviceInfo.screen(context),
            fullScreen = fullScreen,
            navigationBarHeight = navigationBarHeight(context),
            window = window,
            measured = measured,
        )
    }

    /**
     * 界面拿到 Activity 窗口大小后记下来（安卓 11 起是 `WindowManager.getCurrentWindowMetrics().bounds`，
     * 更老的系统由界面按「内容区 + 系统栏」反推）。沉浸式投屏时投屏视图就是这块窗口，所以第一次连接也能按它声明。
     * 存进设置，重启后也用它。
     */
    fun onWindowArea(context: Context, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val screen = DeviceInfo.screen(context)
        val settings = AppSettings(context)
        val stored = settings.windowArea?.let { WindowArea.parse(it) }
        val same = stored != null && stored.width == width && stored.height == height &&
            stored.screenWidth == screen.width && stored.screenHeight == screen.height
        if (same) return
        settings.windowArea = WindowArea(width, height, screen.width, screen.height).encode()
    }

    /**
     * 投屏视图布局好以后报告它实际占的像素（[io.github.gcbond.openhc.projection.ProjectionView] 调，任意线程）。
     * 存进设置，重启后也按它声明；整屏尺寸变了旧值会自动作废（见 [ProjectionArea.isUsableFor]）。
     */
    fun onProjectionArea(context: Context, width: Int, height: Int, fullScreen: Boolean) {
        if (width <= 0 || height <= 0) return
        val screen = DeviceInfo.screen(context)
        val settings = AppSettings(context)
        val window = settings.windowArea?.let { WindowArea.parse(it) }
        val stored = settings.projectionArea?.let { ProjectionArea.parse(it) }
        val same = stored != null && stored.width == width && stored.height == height &&
            stored.fullScreen == fullScreen && stored.window == window &&
            stored.screenWidth == screen.width && stored.screenHeight == screen.height
        if (same) return
        settings.projectionArea = ProjectionArea(width, height, fullScreen, screen.width, screen.height, window).encode()
    }

    /** 连接服务可能先于首页启动，尚未量到系统栏时使用系统默认值。 */
    fun statusBarHeight(context: Context): Int =
        measuredStatusBarHeight ?: systemBarHeight(context, "status_bar_height")

    fun navigationBarHeight(context: Context): Int =
        measuredNavigationBarHeight.takeIf { it > 0 } ?: systemBarHeight(context, "navigation_bar_height")
    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun systemBarHeight(context: Context, name: String): Int {
        val id = context.resources.getIdentifier(name, "dimen", "android")
        return if (id != 0) context.resources.getDimensionPixelSize(id) else 0
    }
}

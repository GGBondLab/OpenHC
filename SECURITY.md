# 安全说明

- 仓库里不放连接参数和安装包签名凭据，每次提交都有自动检查（[`tools/check_public_tree.py`](tools/check_public_tree.py)）。
- 从源码构建需要自己准备连接参数文件，见 README「构建」。
- 诊断日志供本地排查使用。请勿公开日志、配对记录、连接参数或签名凭据。
- 发现安全问题，请用 GitHub 的私密漏洞报告（仓库页「Security」→「Report a vulnerability」），不要公开发 Issue。

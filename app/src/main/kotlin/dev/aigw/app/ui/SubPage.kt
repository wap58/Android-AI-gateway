package dev.aigw.app.ui

/** 「设置」页里可进入的二级页面。 */
sealed interface SubPage {
    /** 某个供应商的详情（账号、登录、专属设置）。 */
    data class ProviderDetail(val providerId: String) : SubPage

    /** 新建（key 为 null）或编辑某个自定义供应商。 */
    data class CustomProviderEdit(val key: String?) : SubPage

    data object Usage : SubPage

    /** 账号导入导出：按供应商与账号备份、迁移凭证。 */
    data object AccountTransfer : SubPage

    /** 任务中心：批量签到与额度刷新。 */
    data object TaskCenter : SubPage

    /**
     * 单个账号的成长任务明细（从供应商详情的「一键任务」进来）。
     *
     * 独立成页而不是塞在账号卡里：任务动辄十几条，卡内展示会把卡片撑到两三屏，
     * 其他账号被挤到很下面。
     */
    data class ProviderTaskCenter(val providerId: String, val uid: String) : SubPage

    /** 今日免费模型清单：首页跑马灯点进来，看全部免费模型。 */
    data object FreeModels : SubPage

    /** 额度中心：按供应商查看额度包明细。 */
    data object CreditCenter : SubPage

    /** 某个供应商的额度包明细。 */
    data class ProviderCredits(val providerId: String) : SubPage

    data object KeepAlive : SubPage

    /** 代理设置：按供应商管理是否走代理。 */
    data object Proxy : SubPage

    /** 内网穿透：i996.me 反向隧道。 */
    data object Tunnel : SubPage

    /** 接入设置：端口与 API Key。 */
    data object ApiSettings : SubPage

    /** 安全防护：反审核脱敏与账号级限速。 */
    data object SecurityProtection : SubPage

    /** 并发与容错：并发闸门、重试退避与熔断器。 */
    data object Resilience : SubPage

    /** 请求改写：模型别名、system 提示词追加与思考标签清理。 */
    data object RequestRewrite : SubPage

    /** 外观主题：明暗模式、配色方案与金色文字。 */
    data object AppearanceTheme : SubPage

    /** 模型列表：从供应商页顶栏右侧进入（底栏已不设独立入口）。 */
    data class Models(val highlight: String? = null) : SubPage

    /** 软件更新：版本、更新通道与下载（从「设置 → 关于软件」的版本号进入）。 */
    data object Update : SubPage

    /** 崩溃日志：应用异常退出时的堆栈记录。 */
    data object CrashLog : SubPage
}

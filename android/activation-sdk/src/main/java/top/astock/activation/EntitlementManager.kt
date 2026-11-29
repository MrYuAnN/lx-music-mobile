/*
 * 权益状态机（自净屏 M3 抽取；决策 #5/#7：无账号 key + 服务端 receipt）
 * 基于 RethinkDNS (Apache-2.0) 二次开发
 *
 * 状态：Unactivated（未激活）/ Active（会员，exp=0 永久）/ Expired（到期）。
 * receipt 由平台服务密钥签发，本地 Ed25519 验签（公钥未配置时跳过验签）。
 *
 * 时钟回拨防护（审查 I-2）：last_seen 单调时间戳与 receipt 一起存 SharedPreferences，
 * 用 Android Keystore HMAC 做完整性保护——被篡改即整体判 Unactivated（fail-safe）；
 * 到期判定用 effectiveNow = max(系统时间, last_seen)，回拨无法把到期时间倒回去。
 *
 * 服务端权威：refreshOnStart() 重放 activate 刷新 receipt；网络失败保留本地态
 * （离线宽限语义）；403 已吊销/无效清权（人工收权），已过期不清码——2026-08-27
 * 拍板：自然过期保留记录至续费，展示层按 per-app 到期即时变红。
 *
 * 配置：apiBase/productId/deviceSalt/servicePubkeyHex 等由宿主经 ActivationSdk.init()
 * 注入（单源见 ActivationSdk），本类不持有任何宿主专属常量。
 */
package top.astock.activation

import android.content.Context
import android.util.Base64
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.KeyGenerator
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

object EntitlementManager {

    private const val TAG = "EntitlementMgr"
    private const val PREFS = "jingping"
    private const val K_DEVICE_ID = "device_id"
    // DRM 锚成功读取值（2026-11-24）：strict 三元组下「读失败→空值」会被判成另一台
    // 机器，故缓存上次成功值兜底；卸载重装仍在（硬件锚稳定），恢复出厂/换机清空。
    private const val K_DRM_ID = "drm_id_cached"
    private const val K_LICENSE_KEY = "license_key"   // 旧单码（迁移源）
    private const val K_RECEIPT = "receipt_json"      // 旧单码 receipt（迁移源）
    // 多 key 存储（2026-08-22 拍板：每 App 一个码）：app→key 归属映射 + key→receipt
    private const val K_APP_KEYS = "app_keys_json"    // {"fanqie":"JP-A",...}（2026-11-07 归属退役：停写+零读者，存量残留靠 clear() 全清兜底）
    private const val K_RELAY_MODE = "relay_mode"     // 服务端段接力能力位（v2.4 批3；单调置位，clear 全清）

    /** relay 能力位读取（v2.4 批4 宿主门控）：宿主 Q7 确认弹窗退役/解绑回落预告等
     *  relay-only 行为的门=本标记。语义=「服务端已知支持段接力」——激活/巡检任一通道
     *  携带 relay:true 即置位（persist 单调）；fresh install 未联网前 false=保守走 legacy
     *  交互（legacy 服务端 merge 剥离语义仍需确认，防静默烧码）。 */
    fun relayMode(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_RELAY_MODE, false)
    private const val K_RECEIPTS = "receipts_json"    // {"JP-A":{...},"JP-B":{...}}
    private const val K_PRIMARY = "primary_key"       // 主码=recomputePrimary 单源重算（B4-4 选主归一，CZ- 充值目标跟随主行）
    private const val K_LAST_SEEN = "last_seen"
    // D-07 撤权离线宽限锚（2026-11-25 批 3，35 拍板「新锚点=最近一次服务端确认
    // 时刻 max 单调」）：binding-check/激活族任何结构化服务端应答即刷新（max 单调
    // 防回拨），窗口判定并入 graceAwareNow seam。
    private const val K_LAST_SERVER_CONFIRM = "last_server_confirm"

    /** grace 超窗哨兵钟值（graceAwareNow 产出 / validAt 识别的隐式协议点，合并审查
     *  S3 收口为具名常量防第二消费点误判；超窗=离线宽限耗尽，此刻任何有限 exp 都
     *  判过期）。**勿与排序 tie-break 的 Long.MAX_VALUE 混用**——后者是 pickPrimary
     *  纯排序哨兵，语义无关。 */
    private const val GRACE_EXPIRED_NOW = Long.MAX_VALUE
    private const val K_MAC = "state_mac"
    // 绑定态标记（2026-08-27 三态模型）：{"JP-A":"unbound"|"bound_other"}；缺省=本机绑定中。
    // 仅作展示与本地停权过滤，服务端 /api/binding-check 是唯一权威且巡检会持续重写，
    // 故不纳入 state MAC。BindingSelf 用「无条目」表达（免恒写）。
    private const val K_KEY_BINDING = "key_binding_json"
    const val BINDING_MARK_UNBOUND = "unbound"        // 无任何在绑设备（解绑后）
    const val BINDING_MARK_OTHER = "bound_other"      // 已被其它手机绑定
    const val BINDING_INTENT_BIND = "bind"            // /activate intent：用户主动绑定

    // 激活族 200 响应本地校验失败拆分（2026-11-18 排查批：JP-JFXRM 设备全激活族
    // 响应不落盘+409 重领实证=手机侧单点，原文案两分支同串无法区分验签/解析——
    // 对标 RevenueCat signatureVerificationFailed 独立错误码模式：文案给用户自助
    // 动作、errCode 给日志/诊断分派，展示与协议解耦同 mapError 先例）
    const val ERR_SIG_VERIFY = "signature_verification_failed"  // 验签不过=响应疑似被链路篡改
    const val ERR_RESP_PARSE = "response_parse_failed"          // 结构解析异常=响应形状不符
    const val ERR_RELEASE_LIMIT = "release_limit"               // 解绑限额用尽（服务端结构化值，自然月口径）
    // 版本门槛 426 服务端 error 原码（方案 v3 批B1）：钩子触发判定与 mapError 文案
    // 分支同源引用（审查 S-1——原两处裸字面量防漂移）
    const val ERR_UPGRADE_REQUIRED = "upgrade_required"
    const val MSG_SIG_VERIFY = "服务响应签名校验失败：当前网络可能拦截了数据，请切换流量/WiFi或关闭代理/VPN后重试"
    const val MSG_RESP_PARSE = "服务响应数据异常，请稍后再试"
    // 验签失败诊断上报节流（随 /app/install 附 diag 字段；每设备每日 1 条防风暴）
    private const val K_DIAG_LAST_DAY = "verify_fail_diag_last_day"

    // 解绑限额自然月口径（2026-11-18 拍板，服务端 /device/release 闸同步改自然月）：
    // 每码最近自助解绑的年月记录（键=本前缀+key 原文，值=东八区 "yyyy-MM"）。
    // 仅 App 侧「快路径提示」用非硬闸——服务端唯一事实源；独立 SP 键不进 state MAC，
    // 不受 clearKey/clear 清理（清权益≠清配额历史）。
    private const val K_LAST_RELEASE_YM = "last_release_ym_"

    // binding-check 巡检节流（2026-08-27 方案A'）：onResume 级调用压平到 3 分钟一次，
    // 防再打穿服务端 /IP/日 配额。显式通道——码详情页打开 bindingCheckNow / 绑定本机 /
    // 输码激活——不经此路径不受限，实时性不受影响。失败也计入窗口（防 429 风暴重试）。
    @Volatile
    private var lastBindingCheckAt = 0L
    private const val BINDING_CHECK_MIN_INTERVAL_MS = 3 * 60_000L
    const val K_PRIVACY_CONSENTED = "privacy_consented"

    private const val KEYSTORE_ALIAS = "jingping_state_mac"
    private val markLock = Any() // 绑定态标记 dict 读改写互斥（审查 O-S3）
    private const val ROLLBACK_TOLERANCE_MS = 5 * 60 * 1000L

    // DRM 锚进程内缓存（2026-11-24）：首次成功读取后钉住，避免巡检按码反复构造
    // MediaDrm；进程重启后从 SharedPreferences 恢复。@Volatile 防 IO 线程间撕裂。
    @Volatile // 防 IO 线程间撕裂；App 端审查 S-4 复核通过（已有声明，无需重复）
    private var drmIdMemo: String? = null

    // 首启免费试用 claim（2026-10-13 拍板）节流键：非权益数据不进 state MAC。
    // 退避序列 10s→5min→30min→6h 封顶（失败累计；请求前先记时间防 429 风暴）。
    // 首档 10s（2026-10-14 拍板③）：无网/失败首启的回前台快速自愈。
    private const val K_TRIAL_FAILS = "trial_claim_fails"
    private const val K_TRIAL_LAST = "trial_claim_last_at"
    private const val K_TRIAL_DONE = "trial_claim_done"   // 命中原码已过期（购买墙）后不再空转
    private const val K_TRIAL_DONE_AT = "trial_claim_done_at" // DONE 锁落锁时刻（TTL 放行判定）
    private const val K_TRIAL_PENDING = "trial_welcome_pending" // 首启资格待弹（Application 前置判定）
    private const val K_TRIAL_WELCOMED = "trial_welcomed"       // 资格卡已弹过（弹一次）
    private val TRIAL_BACKOFF_MS = longArrayOf(10_000L, 5 * 60_000L, 30 * 60_000L, 6 * 3_600_000L)

    // DONE 锁 TTL（2026-11-27 拍板 1h）：锁死场景仅存在于 Unactivated+服务端返死码
    // （proof-P0 类事故——正常试用结束的用户 state=Expired，被 claim 入口 Unactivated
    // 检查拦截不经过此锁）。服务端侧事故修复后，到期放行一次 claim 即自愈；重试若仍
    // expired 会重新落锁刷新时间戳。防薅不受影响：一人一次试用闸在服务端幂等层。
    private const val TRIAL_DONE_TTL_MS = 3_600_000L

    /** 试用 tier 契约字面量（与平台仓 store.TrialTier 同串；跨端无共享包，改动必须成对）。
     *  2026-10-15 组1 块4 起降级为过渡回落（kind 缺失时比对），与过渡分支同批退役
     *  （退役条件：entitlement_kind 全端覆盖两个发版周期后删除本常量与回落分支）。 */
    const val TRIAL_TIER = "auto3"

    /** 体验卡（付费试用卡）tier 名单（2026-10-24 体验卡禁自助解绑；服务端对体验卡
     *  禁自助解绑——一码一用锁首绑设备，跨设备轮薅防线，UI 据此隐藏解绑入口）。
     *  合并审查 S10-3：值域单源化 Canonical.TRIAL_TIERS（canonical.TrialTiers 生成
     *  投影，与后端 TierCN 键集/平台 trial-claim 枚举三端同源）。注意与 TRIAL_TIER
     *  （auto3 首启免费试用）是两套体系——isTrial() 判的是后者，勿混用。 */
    fun isTrialCardTier(tier: String): Boolean = tier in Canonical.TRIAL_TIERS

    /** 权益类型语义（组1 块3 契约字段，平台 activationResp 顶层 entitlement_kind 下发；
     *  值域=平台 entitlementKind 函数单源（trial/paid，对标 RevenueCat periodType 裁剪）。
     *  本常量为 App 侧单点字面量，非跨端比对（跨端比对已由 kind 语义化消灭）。 */
    const val KIND_TRIAL = "trial"
    // 双入口并发去重（审查 S2）：冷启动/resumeCore/Worker 三触发点可并发进入，
    // K_TRIAL_LAST 读-写非原子（SP apply 异步）——in-flight 标志保证单飞。
    // tryBegin/endClaim 抽出（组1 块4 测试 seam）：单飞语义纯 JVM 可测。
    private val trialInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun tryBeginClaim(): Boolean = trialInFlight.compareAndSet(false, true)
    internal fun endClaim() { trialInFlight.set(false) }

    // I9（审查）：current() 进程内短缓存——per-app 化后调用点从集中式分散为每卡
    // 状态行/横幅/剪贴板 chip/开关回填，onResume 一帧曾串行 7 次 current() = 14 次
    // Keystore HMAC binder IPC + 14 次写盘，主线程帧预算不可承受（Guardsquare：
    // Never call Android Keystore on the main thread）。2s TTL 足以合并同帧调用；
    // persist/clear/refreshOnStart 后失效，权益变更即时生效。
    private var cachedState: State? = null
    private var cachedStateAt = 0L
    private const val STATE_CACHE_TTL_MS = 2000L
    private var lastSeenWriteAt = 0L
    private const val LAST_SEEN_THROTTLE_MS = 60_000L

    fun invalidateStateCache() {
        cachedState = null
        cachedStateAt = 0L
    }

    /**
     * per-app 权益（决策 #6：{app: expiry}，0 = 永久）。
     * apps = expiries 的 key 集合；v1 老 receipt 本地展开为各 app 同值（离线老用户自愈）。
     */
    data class Entitlement(
        val keyId: String,
        val expiries: Map<String, Long>, // app → unix 秒；0 = 永久
        val tier: String,
        val deviceLimit: Int,
        // 权益类型语义（组1 块3）：服务端 entitlement_kind 下发的「是否试用档」真源；
        // 空串=旧持久化/旧服务端（过渡期按 tier==TRIAL_TIER 回落，见 isTrialEntitlement）
        val kind: String = "",
    ) {
        val apps: List<String> get() = expiries.keys.toList()

        /** 是否试用档（组1 块4：语义化判定单源——kind 优先，缺失回落 tier 比对过渡） */
        fun isTrial(): Boolean = kind == KIND_TRIAL || (kind.isEmpty() && tier == TRIAL_TIER)
    }

    sealed class State {
        object Unactivated : State()
        data class Active(val e: Entitlement) : State()
        data class Expired(val e: Entitlement) : State()
    }

    /** 绑定设备行（2026-08-27 设备管理面板）：deviceId 为完整盐化哈希，仅持码方可经
     *  /api/binding-check 获取，暴露面与 key 本身等同 */
    data class BoundDevice(
        val deviceId: String,
        val deviceName: String,
        val boundAt: Long,
        val isSelf: Boolean,
    )

    /** 单码绑定态快照：mark 同 bindingState 口径（null=本机在绑）；devices=当前在绑设备 */
    data class BindingInfo(val mark: String?, val devices: List<BoundDevice>)

    /** 解绑结构化结果（v1.4）：errCode 三值+null（网络异常与非结构化应答统归 null）——
     *  多语言宿主 i18n 消费；userMessage 保持中文原文（旧宿主文案通道+兜底双轨） */
    data class ReleaseOutcome(val ok: Boolean, val errCode: String?, val userMessage: String)

    // v1.4：服务端错误串→结构化码；非四值（空/未识别）归 null=网络或非结构化应答。
    // release_mismatch（2026-11-26 解绑三元组闸，服务端 sentinelErrResp 同批新增）。
    internal fun releaseErrCode(err: String): String? = when (err) {
        "not_bound", "trial_no_release", "release_limit", "release_mismatch" -> err
        else -> null
    }

    // v1.4：解绑失败文案单源（not_bound/trial_no_release 自原 when 分支逐字迁入；
    // release_limit 口径随窗口演进：2026-11-03 改「每 30 天限 1 次」对齐 4176cbf
    // 滚动窗，2026-11-18 服务端改自然月闸同步改「每自然月限 1 次」——旧宿主消费
    // Result.message/String? 即此文案；remote 仅影响 not_bound 措辞）。
    // release_mismatch（2026-11-26 拍板）：本机三元组与码绑定行不一致——覆盖两类
    // 触发：①他机/克隆机试图解绑他机占用（闸的目标面）②本机刷机/隐私 ROM 锚派生
    // 改写后的合法用户（drmDeviceId 注释自证场景存在）→ 文案统一引导客服，不区分。
    internal fun releaseFailMessage(err: String, httpCode: Int, remote: Boolean): String = when (err) {
        "not_bound" ->
            if (remote) "该设备已不在此码名下，刷新后查看最新列表"
            else "该激活码未绑定本机（可能是已被新激活码顶替，或在其他设备解绑），无需重复解绑"
        "trial_no_release" -> "体验卡为一次性试用权益，不支持解绑或转移设备，如需更换设备请联系客服协助"
        "release_limit" -> "本月解绑次数已用完（每自然月限 1 次，次月 1 日恢复），如需提前解绑请联系客服"
        "release_mismatch" -> "本机与该激活码的绑定记录不一致，无法解绑；如需换绑设备请联系客服协助"
        else -> "服务异常（$httpCode），请稍后再试"
    }

    sealed class AuthResult {
        /** fusedKeys=本次激活事务整码清空+自动释放的被融合旧码（2026-11-04 响应下发，
         *  激活成功即清本地 receipt；旧服务端无此字段=空表，行为退化为现状）。
         *  relay=服务端段接力能力位（v2.4 批3）：persist 落 K_RELAY_MODE 驱动 prune
         *  条件化（relay 无融合→无孤儿概念）；旧服务端缺省 false=legacy 行为 */
        data class Success(
            val e: Entitlement,
            val devices: List<BoundDevice> = emptyList(),
            val fusedKeys: List<String> = emptyList(),
            val relay: Boolean = false,
        ) : AuthResult()
        data class Failure(
            val userMessage: String,
            val errCode: String? = null,
            val devices: List<BoundDevice> = emptyList(),
            val released: Boolean = false,
            // 验签失败诊断载荷（2026-11-18 排查批；仅 ERR_SIG_VERIFY 分支非空）：
            // {pk_fp,canon_hash,skew,did,key,base}——随 /app/install 上报（每设备
            // 每日 1 条），服务端落 op_log verify-fail 供管理侧定位劫持/篡改设备。
            // 纯技术指纹（哈希前缀+时钟偏移秒），无个人信息；旧调用点缺省 null 零影响
            val diag: JSONObject? = null,
        ) : AuthResult()
        // errCode=服务端结构化错误码（如 not_bound/device_bound_other/expired），
        // 巡检按它分派处置；null=无服务端应答（网络失败等），一律走离线宽限。
        // 展示文案与协议判定解耦（审查 I2：文案即协议曾使停权分派依赖中文子串）。
        // released=binding-check expired 应答附带「该码对本机绑定已释放」（融合
        // auto-release/解绑失效码，2026-11-04 同步缺口修复）——expired+released 即清
        // 本地 receipt；仅新服务端下发，旧服务端缺省 false 行为不变（向后兼容）
    }

    /** 重装稳定设备标识盐（2026-09）：Android ID 盐化哈希，后端只见哈希值。
     *  盐值由宿主经 ActivationSdk.init 注入（换盐=全部存量设备指纹失效，不可变）。 */
    private val SALT_DEVICE_ID: String get() = ActivationSdk.deviceSalt

    fun deviceId(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = p.getString(K_DEVICE_ID, "").orEmpty()
        if (id.isEmpty()) {
            id = stableDeviceId(context)
            if (id.isEmpty()) id = UUID.randomUUID().toString()
            p.edit().putString(K_DEVICE_ID, id).apply()
        }
        return id
    }

    /**
     * 重装稳定设备标识（2026-09 拍板）：Settings.Secure.ANDROID_ID 的 SHA-256+盐哈希。
     * 同设备、同签名重装/升级不变（出厂恢复或换签名才变），供重装后按设备自动恢复激活；
     * 后端仅见哈希值，不暴露原始硬件标识。个别设备 ANDROID_ID 取不到 → 返回空串，
     * 调用方回退随机 UUID（该设备无法自动找回）。
     */
    private fun stableDeviceId(context: Context): String {
        val androidId = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            )
        }.getOrNull().orEmpty()
        if (androidId.isBlank()) return ""
        return sha256Hex(androidId + SALT_DEVICE_ID)
    }

    /**
     * MediaDRM 设备唯一 ID 盐化哈希（2026-10-13 双锚第二锚；2026-11-24 加缓存）：
     * Widevine plugin 的 PROPERTY_DEVICE_UNIQUE_ID。卸载重装稳定、多数设备恢复出厂
     * 不变、root 难改（多来源一致；官方 API 不承诺持久性，GrapheneOS 等隐私系统会
     * 派生改写）。
     *
     * 2026-11-24 起该值参与服务端 strict 三元组比较（binding-check / restore /
     * entitlements / code-overlap 也上报），旧语义「读取失败→空串→服务端回落单锚」
     * 已不成立：行内锚非空时，本次读空会被判成「另一台机器」→ 本机被停权。故缓存
     * **上次成功读取**的锚（SharedPreferences + 进程内）：读取失败/空数组时复用缓存，
     * 从未成功过才返回 ""（真·无 Widevine，服务端按空锚通配补写）。顺带把巡检按码
     * 多次构造 MediaDrm（≈15-25ms/次）的开销压到一次。
     * 隐私：与 stableDeviceId 同款 SHA-256+盐，后端只见哈希不暴露原始标识。
     */
    fun drmDeviceId(context: Context): String = drmProbe(context).first

    /**
     * MediaDRM 单会话双读（v1.8.5 硬件锚 §6.1）：锚哈希 + Widevine 安全级别同会话取
     * （构造 ≈15-25ms/次——:312 开销注记勘正：v1.8.5 起一次会话取两值，热路径构造
     * 次数不随新字段增加）。级别=本次实时读、**不缓存**（会话级语义 §4：合法 L1
     * 设备一次降级播放会读到 L3——服务端降级一致性判定 r11 两条观测才降级，App 缓存
     * 会把真 L3 冻结成 L1 假边）。级别入口选型 §11-⑨ 挂真机验证拍板；
     * PROPERTY_SECURITY_LEVEL 为业界通行读法。返回 (锚哈希, 级别 'L1'/'L3'/原样；读失败="").
     * 隐私：与 stableDeviceId 同款 SHA-256+盐，后端只见哈希不暴露原始标识。
     */
    internal fun drmProbe(context: Context): Pair<String, String> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = drmIdMemo ?: p.getString(K_DRM_ID, "").orEmpty()
        val probe = runCatching {
            // Widevine UUID（业界通行常量 EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED）
            val drm = android.media.MediaDrm(java.util.UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"))
            val id: ByteArray?
            val lvl: String
            try {
                id = drm.getPropertyByteArray(android.media.MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
                // 级别读独立容错（App 端审查 I-2）：级别读异常不牵连锚哈希——首装
                // （缓存空）设备上若整包置空，drm_id 恒空=恒 legacy、串码窗口不收敛
                //（2026-11-24 缓存机制要防的面）；空串本就是合法级别值
                // "securityLevel"=MediaDrm 文档键（返回 'L1'/'L3'/其他；该模块对此
                // 常量名不可解析，字面量侧写——入口选型 §11-⑨ 挂真机验证拍板）
                lvl = runCatching { drm.getPropertyString("securityLevel") ?: "" }.getOrDefault("") // ?: 防"成功返回 null"（Robolectric/部分 ROM——getOrDefault 不替换 null 成功值；test37 批单测抓到的 NPE）
            } finally {
                runCatching { drm.release() }
            }
            val hash = if (id == null || id.isEmpty()) ""
            // and 0xFF 防 %x 对 Byte 符号扩展输出 8 字符（审查 S1：保持通行 hex 惯例，
            // 防未来第二实现按直觉重算不一致）
            else sha256Hex(id.joinToString("") { "%02x".format(it.toInt() and 0xFF) } + SALT_DEVICE_ID)
            hash to lvl
        }.getOrDefault("" to "")
        val v = resolveDrmId(probe.first, cached)
        if (v.isNotEmpty()) {
            drmIdMemo = v
            if (v != cached) p.edit().putString(K_DRM_ID, v).apply()
        }
        return v to probe.second
    }

    /** 锚取值策略（纯函数，JVM 可测）：本次读到非空→新值；读空/失败→复用上次成功值。 */
    internal fun resolveDrmId(read: String, cached: String): String = read.ifEmpty { cached }

    /**
     * 设备身份三元组字段（2026-11-24 服务端三元组改造，方案 device-identity-final3.md §6）：
     * binding-check / restore / entitlements / code-overlap 必须**同时显式带**
     * `device_name` 与 `drm_id`——服务端按「键是否存在」区分新旧客户端，缺一个即回落
     * legacy（等于本机身份根本没上报，串码窗口不收敛）；无 Widevine 设备 `drm_id`
     * 为空串也要带。机型用 Build.MODEL 原码（服务端 devices.device_name 存的就是它，
     * 中文显示名在服务端/管理台映射层做）。
     * v1.8.5 硬件锚扩字段（§6.1）：四键恒在、空值保留——新增 `ssaid_anchor`
     * （复用 stableDeviceId() 同公式同域，实时值；device_id 为缓存值且永久冻结，
     * 两者可异：UUID 兜底设备）/ `drm_level`（Widevine 安全级别 'L1'/'L3'/''，
     * 会话级实时读，§11-⑨ 入口选型挂真机验证）。服务端 1.8.5 形状判定=带任一新键。
     * 纯函数（JVM 可单测）：四键恒在、空值保留。
     */
    internal fun deviceIdentityPairs(deviceName: String, drmId: String, ssaidAnchor: String, drmLevel: String): Map<String, String> =
        mapOf("device_name" to deviceName, "drm_id" to drmId,
              "ssaid_anchor" to ssaidAnchor, "drm_level" to drmLevel)

    /**
     * 端点请求体单源（2026-11-24 审查 S-1/S-2）：base 放端点自有字段（key/code/
     * device_id/intent…），三元组两键由本函数统一补齐——六处调用点（activate /
     * trial-claim / binding-check ×2 / entitlements / code-overlap）不再各拼一遍。
     * 纯函数（JVM 可测）：两键恒在，`JSONObject` 保留空串键。
     */
    internal fun identityPayload(
        base: Map<String, String>,
        deviceName: String,
        drmId: String,
        ssaidAnchor: String,
        drmLevel: String,
    ): JSONObject = JSONObject(base + deviceIdentityPairs(deviceName, drmId, ssaidAnchor, drmLevel))

    /** 本机请求体：Build.MODEL 走 `?: ""` 兜底（null 值会被 JSONObject 当删键 → legacy）。 */
    private fun bodyWithIdentity(context: Context, base: Map<String, String>): JSONObject {
        val (drm, lvl) = drmProbe(context)
        return identityPayload(base, android.os.Build.MODEL ?: "", drm, stableDeviceId(context), lvl)
    }

    /** 本机身份键值对（公开：App 安装上报/下单复用，与端点请求体同源）。 */
    fun deviceIdentityMap(context: Context): Map<String, String> {
        val (drm, lvl) = drmProbe(context)
        return deviceIdentityPairs(android.os.Build.MODEL ?: "", drm, stableDeviceId(context), lvl)
    }

    /**
     * restore GET URL（2026-11-24）：三元组参数必须**显式带**（服务端用 `q.Has`
     * 判 strict，空值也算「新客户端」），不能因为值为空就省略；机型可能含空格/中文，
     * 逐个 URLEncoder 编码。纯函数（JVM 可单测）。
     */
    internal fun restoreUrl(
        apiBase: String,
        deviceId: String,
        deviceName: String,
        drmId: String,
        ssaidAnchor: String,
        drmLevel: String,
    ): String =
        apiBase.trimEnd('/') + "/api/restore?device_id=" + java.net.URLEncoder.encode(deviceId, "UTF-8") +
            "&device_name=" + java.net.URLEncoder.encode(deviceName, "UTF-8") +
            "&drm_id=" + java.net.URLEncoder.encode(drmId, "UTF-8") +
            "&ssaid_anchor=" + java.net.URLEncoder.encode(ssaidAnchor, "UTF-8") +
            "&drm_level=" + java.net.URLEncoder.encode(drmLevel, "UTF-8")

    /** 主 key（pickPrimary 单源重算，B4-4 选主归一）：CZ- 充值码默认目标跟随主行 */

    fun storedKey(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_PRIMARY, "").orEmpty()

    // app → 归属 key 映射（appKeys/keyForApp）2026-11-07 整体退役：computeCurrent 改跨码
    // 聚合（见 mergeExpiries）后归属过滤无消费方，persist/clearKey 停写 K_APP_KEYS
    // （grilling 2026-11-06 D3 拍板；三席审查 I-1 补全清场边界）

    /** key → receipt JSON 映射（多码；含旧单码迁移） */
    private fun receiptsMap(p: android.content.SharedPreferences): Map<String, String> {
        p.getString(K_RECEIPTS, null)?.let {
            runCatching {
                val o = JSONObject(it)
                return o.keys().asSequence().associateWith { k -> o.getString(k) }
            }
        }
        val legacyKey = p.getString(K_LICENSE_KEY, null) ?: return emptyMap()
        val legacyRcpt = p.getString(K_RECEIPT, null) ?: return emptyMap()
        return mapOf(legacyKey to legacyRcpt)
    }

    private fun bindingMarks(p: android.content.SharedPreferences): MutableMap<String, String> =
        runCatching {
            val o = JSONObject(p.getString(K_KEY_BINDING, "{}"))
            val m = mutableMapOf<String, String>()
            o.keys().asSequence().forEach { k -> m[k] = o.getString(k) }
            m
        }.getOrDefault(mutableMapOf())

    /** 该码当前绑定态标记：null=本机正常在绑（KeyInfoSheet 三态卡片用） */
    fun bindingState(context: Context, key: String): String? =
        bindingMarks(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))[key]

    /** 是否存在任一处于停权态的码（unbound/bound_other）——首页停权提示条判定
     *  （审查 PM-I1：单码用户被解绑后首页不得伪装成「从未购买」） */
    fun hasSuspensionMark(context: Context): Boolean =
        bindingMarks(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).isNotEmpty()

    private fun setBindingMark(p: android.content.SharedPreferences, key: String, state: String?) {
        // 全量读改写 JSON dict 非原子（审查 O-S3）：锁住复合段防巡检/激活并发丢更新；
        // 丢更新危害本身有界（服务端权威+巡检重写），此处防御性加固即可
        synchronized(markLock) {
            val m = bindingMarks(p)
            if (state == null) {
                if (m.remove(key) == null) return
            } else {
                m[key] = state
            }
            p.edit().putString(K_KEY_BINDING, JSONObject(m).toString()).apply()
        }
    }

    fun privacyConsented(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_PRIVACY_CONSENTED, false)

    fun markPrivacyConsented(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(K_PRIVACY_CONSENTED, true).apply()
    }

    /** 当前权益态（读本地 receipt；时钟防护 + 完整性校验；2s 进程内缓存见字段注释） */
    fun current(context: Context): State {
        val nowMs = System.currentTimeMillis()
        cachedState?.let { if (nowMs - cachedStateAt < STATE_CACHE_TTL_MS) return it }
        val st = computeCurrent(context)
        cachedState = st
        cachedStateAt = System.currentTimeMillis()
        return st
    }

    private fun computeCurrent(context: Context): State {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!verifyStateMac(p)) {
            Log.w(TAG, "state mac mismatch (tampered?), fail-safe to Unactivated")
            clear(context)
            return State.Unactivated
        }
        val rcpts = receiptsMap(p)
        if (rcpts.isEmpty()) return State.Unactivated
        // 多码聚合（2026-11-07 归属退役，grilling D1/D2 拍板）：跨码聚合取每 app 真实
        // 可用截止（任一码永久=0 优先，否则 max）——relay 段接力保证段链连续，聚合值
        // =paid-through 口径（业界对齐，杜绝「排队 37 天却按当前段催过期/到点锁闸」）。
        // v2.4 §五.2「设备级聚合归 SDK computeCurrent」分工不变，聚合算法由归属单源
        // 演进为跨码聚合（与服务端 segAgg 同语义；演进登记见 pricing-model §五.2）。
        // 任一 app 有效 → Active。绑定态标记非空的码不并入（unbound/bound_other 按码
        // 停权，S2 口径：融合 auto-release 的旧码不受全局牵连）——停权排除在 anchored
        // 构建处，与聚合正交
        val marks = bindingMarks(p)
        val anchored = rcpts.mapNotNull { (key, rcpt) ->
            if (marks[key] != null) null else parseReceipt(rcpt)?.let { key to it }
        }
        // 聚合元数据（keyId/tier/kind/deviceLimit）锚定 paid>trial 优先（2026-11-04 登记项
        // 转正：按源购买上线后试用+正价并存成真实主路径，原「首个未停权码」锚随 SP JSON
        // 键序漂移，残留试用码会让 isTrial 误报 trial——首个非试用码优先，无则回退首个）。
        // 聚合口径下 anchor 与 merged 内容脱钩成常态（merged 来自全部码）
        val anchor = anchored.firstOrNull { !it.second.isTrial() } ?: anchored.firstOrNull()
        var keyId = ""
        var tier = ""
        var kind = ""
        var deviceLimit = 1
        if (anchor != null) {
            keyId = anchor.second.keyId; tier = anchor.second.tier
            kind = anchor.second.kind; deviceLimit = anchor.second.deviceLimit
        }
        val merged = mergeExpiries(anchored)
        if (merged.isEmpty()) return State.Unactivated
        touchLastSeen(p)
        val effNow = graceAwareNow(p)
        val ent = Entitlement(keyId = keyId, expiries = merged, tier = tier, deviceLimit = deviceLimit, kind = kind)
        val anyValid = anyActive(merged, effNow)
        return if (anyValid) State.Active(ent) else State.Expired(ent)
    }

    fun isEntitled(context: Context, app: String): Boolean {
        val st = current(context)
        if (st !is State.Active) return false
        val exp = st.e.expiries[app] ?: return false
        return validAt(exp, graceAwareNow(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))
    }

    /** 是否存在任一 app 即将到期（≤3 天，含已到期的单独走 per-app 状态行）；永久不计数。
     *  T4 豁免注（代码审 S-4，2026-11-04）：复合窗口谓词（非 0 且在期且 ≤3d）不收编
     *  判定 seam——真值部分与 validAt 重合、窗算术属展示参数域（拍板 #7 豁免同源） */
    fun expiringSoon(context: Context): Boolean {
        val st = current(context)
        if (st !is State.Active) return false
        val now = graceAwareNow(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
        return st.e.expiries.values.any { it != 0L && it > now && it - now <= 3 * 86400 }
    }

    /** 某 app 的到期时间（unix 秒，0=永久）；无该 app 权益返回 null */
    fun expiryOf(context: Context, app: String): Long? {
        val st = current(context)
        if (st !is State.Active) return null
        return st.e.expiries[app]
    }

    /**
     * 激活（key）或续费（充值码自动识别：CZ- 前缀走 /redeem，其余走 /activate）。
     * 成功后 receipt 落盘并带 MAC。
     */
    suspend fun activateOrRedeem(
        context: Context,
        input: String,
        merge: Boolean = false,
        // 版本门槛强更钩子开关（方案 v3 批B1 审查 C-3）：仅用户主动路径（默认）触发
        // 钩子；自动链（OrderAutoActivation）传 false——426 维持其静默 blockedCodes 语义
        userInitiated: Boolean = true,
    ): AuthResult = withContext(Dispatchers.IO) {
        val code = input.trim().uppercase().replace(" ", "")
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val (path, body) = if (code.startsWith("CZ-")) {
            val key = storedKey(context)
            if (key.isEmpty()) return@withContext AuthResult.Failure(
                "充值码用于续费：请先输入激活码（JP- 开头）开通",
                "local_recharge_needs_jp"
            )
            // 三元组单源（同机判定实体化审查 I-B 2026-11-26）：redeem 与 activate 同族
            // 走 bodyWithIdentity——旧形状会被服务端 §8.3 形状门短路（签名恒不解析，
            // CZ- 续费路径安装证明失效）；服务端 handler 容忍多余键
            "/redeem" to bodyWithIdentity(context, mapOf("code" to code, "key" to key, "device_id" to deviceId(context)))
        } else {
            // 已使用提示（2026-08-22 拍板）：本机已激活过该码 → 直接提示，不发请求。
            // 跨设备已使用由服务端 device_limit(409) 兜住；本机查重只拦同机重复提交。
            // 例外（三态模型 2026-08-27）：该码带解绑/他机标记时放行——「绑定本机」
            // 按钮与手输重新激活的载体；成功与否由服务端上限与绑定纪律裁决。
            // 例外 2（2026-10-14 三席收敛）：merge=true 放行——确认弹窗已告知融合，
            // 同码重输并入其他在绑码的入口；服务端重激活融合幂等裁决
            if (receiptsMap(p).containsKey(code) && bindingMarks(p)[code] == null && !merge) {
                return@withContext AuthResult.Failure("该激活码已使用过", "already_activated_local")
            }
            // 多码模型：JP- 新码激活=并存新 key（响应 apps 归属改新 key，不顶替老码）；
            // intent="bind"=用户主动路径，服务端允许过上限后认领已解绑的历史行。
            // merge=true 仅手动输码确认弹窗之后（doActivateImpl 透传）：服务端重激活
            // 时吸收本机在绑其他码（「剩余时长并入」承诺落地）；claim 命中返原码等
            // 自动路径不带——重装恢复零副作用，防在绑高权益被自动烧进命中码
            // 三元组身份单源（2026-11-24 审查 S-1）：activate 与巡检/权益/输码四端点
            // 共用 identityPayload，避免「一处带、一处漏」的口径分叉。
            val reqBody = bodyWithIdentity(
                context,
                mapOf("key" to code, "device_id" to deviceId(context), "intent" to BINDING_INTENT_BIND),
            )
            if (merge) reqBody.put("merge", true)
            "/activate" to reqBody
        }
        return@withContext when (val r = postAuth(context, path, body)) {
            is AuthResult.Success -> {
                persist(context, code.takeIf { !code.startsWith("CZ-") } ?: storedKey(context), r)
                if (!code.startsWith("CZ-")) {
                    // 孤儿码清理（pruneOrphanedKeys，2026-08-24 legacy 拍板）2026-11-07 随
                    // 归属映射退役删除：relay 段接力无「被顶替」概念（K_RELAY_MODE 单调+
                    // 双产品全切 relay=清理链死路径，grilling D3 拍板）
                    // 手动激活成功=服务端已建立本机绑定 → 解除该码停权标记
                    // （CZ- 纯续期不动 devices，标记必须保留，防「刚续费忽开忽关」审查 I1）
                    setBindingMark(p, code, null)
                    // 被融合码即时清理（2026-11-04 激活域收敛）：fused_keys=服务端融合事务
                    // 整码清空+自动释放的旧码（试用全折/跨源换码，部分融合留痕的旧码有剩余
                    // 权益不下发）——激活当下逐个 clearKey，不再等 binding-check 巡检派生
                    // 发现（「试用码已融合仍显示生效」码卡+试用横幅残留的根因；服务端事务
                    // 事实单源，不依赖第二次网络可达）。防御跳过=新码自身条目
                    for (fused in r.fusedKeys) {
                        if (fused != code) clearKey(context, fused)
                    }
                }
                // 权益事件（2026-11-04 补齐）：激活/续费成功即通知宿主刷新——RN 首页横幅
                // /状态行/码卡列表已订阅 onEntitlementChanged，此前激活不发事件致界面
                // 残留试用态（CLAIMED/RESTORED 只覆盖后台 claim/重装恢复路径）
                notifyEntitlementChanged(EntitlementChange.ACTIVATED)
                r
            }
            else -> {
                // 版本门槛强更钩子（方案 v3 批B1，2026-11-27 拍板）：主动动作路径
                // （输码激活/CZ- 续费）收到 upgrade_required → 宿主强更页。此处是
                // 全 SDK 唯一触发点——巡检 checkKeyOnce（binding-check）不经过本
                // 分支，预告期不拦拍板天然成立；mapError 文案照常回传（强更页
                // 关闭后 underlying 表单仍留有「App 版本过旧」上下文，非双重打断）
                if (userInitiated && r is AuthResult.Failure && r.errCode == ERR_UPGRADE_REQUIRED) {
                    ActivationSdk.onUpgradeRequired?.invoke(context)
                }
                r
            }
        }
    }

    /**
     * 启动时静默刷新（2026-08-27 三态模型拍板）：巡检改打只读 /api/binding-check，
     * 绑定关系只能由主动激活（intent="bind"，activateOrRedeem 路径）变更——服务端
     * 对已解绑行的静默重放一律拒绝（ErrReleased），管理台/用户侧解绑不可被撤销。
     * 本机绑定中=刷新 receipt 并解除停权标记；被他机绑定=清本地记录（2026-11-26
     * 拍板，原「停权保留+绑定本机按钮」口径随远程解绑退役一并废止）；过期不清码
     * 沿用；吊销/无效清除；分派按结构化 errCode（审查 I2：展示文案不再承担协议
     * 职责）；errCode 缺失=无服务端应答，离线宽限保留。
     * 巡检节流（方案A'）：3 分钟最小间隔压平 onResume 级调用，显式通道不受限。
     */
    suspend fun refreshOnStart(context: Context) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now - lastBindingCheckAt < BINDING_CHECK_MIN_INTERVAL_MS) return@withContext
        lastBindingCheckAt = now
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        for (key in receiptsMap(p).keys) checkKeyOnce(context, p, key)
    }

    /**
     * 详情页打开即查（显式通道，不走巡检节流）：单码即时 binding-check，
     * 返回最新绑定态 + 在绑设备列表（设备管理面板数据源）。
     */
    suspend fun bindingCheckNow(context: Context, key: String): BindingInfo =
        withContext(Dispatchers.IO) {
            checkKeyOnce(context, context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), key)
        }

    /** 按源权益视图行（§五.3 展示重构批B；服务端 /api/entitlements 形态投影）。
     *  valid 服务端单源（置灰判据）；state 服务端单源三态 active|queued|expired
     *  （2026-11-04 排队态批——queued=relay 排队段 start>now 待消耗；空串=旧服务端
     *  窗口，App 回落 valid 两态）；段全集含已耗尽（历史折叠区）。 */
    data class EntSegmentView(
        val key: String, val skuName: String, val kind: String,
        val start: Long, val end: Long, val valid: Boolean,
        val state: String = "",
    )

    data class EntSourceView(
        val app: String, val expiry: Long, val valid: Boolean,
        val segments: List<EntSegmentView>,
    )

    /**
     * 按源权益视图（显式拉取，宿主自管节流）：POST /api/entitlements（key+device_id
     * 同 binding-check 鉴权骨架），返回按配置源逐源行。失败（网络/4xx/解析）=null，
     * 宿主回落本地视图（getKeyEntries 聚合）——视图是展示优化面，判定真值仍在本地
     * computeCurrent（unlockSource），拉取失败不阻塞页面。
     */
    suspend fun entitlementsView(context: Context): List<EntSourceView>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val key = storedKey(context)
                check(key.isNotEmpty()) { "本机未开通会员" }
                // 三元组字段（2026-11-24）：本端点服务端鉴权用通配、取数用精确，
                // 会在 self 判定后先补锚——必须带 device_name+drm_id 才能进 strict。
                val body = bodyWithIdentity(context, mapOf("key" to key, "device_id" to deviceId(context)))
                val conn = URL(ActivationSdk.apiBase.trimEnd('/') + "/api/entitlements").openConnection() as HttpURLConnection
                val code: Int
                val respBody: String
                try {
                    // 超时沿主链路 15s 档：视图含段全集数据量大于 codeOverlap 短超时
                    // 5s 先例的查询面；宿主需更快回落可自包 withTimeout
                    conn.connectTimeout = 15000
                    conn.readTimeout = 15000
                    conn.doOutput = true
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
                    conn.setRequestProperty("X-Product", ActivationSdk.productId)
                    // 安装实例签名（同机判定实体化 §8.2；异常=不带头永不拒，§8.4）
                    for ((k, v) in InstallationSigner.signForBody(context, body, "POST", "/api/entitlements")) {
                        conn.setRequestProperty(k, v)
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    code = conn.responseCode
                    respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.use { it.readText() } ?: ""
                } finally {
                    // disconnect 入 try/finally（claimTrial S4 修复同款骨架：异常路径
                    // 不泄漏连接）
                    conn.disconnect()
                }
                if (code != 200) return@runCatching null
                val arr = JSONObject(respBody).optJSONArray("sources") ?: return@runCatching null
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val segArr = o.optJSONArray("segments")
                    val segs = (0 until (segArr?.length() ?: 0)).mapNotNull { j ->
                        segArr!!.optJSONObject(j)?.let { sg ->
                            EntSegmentView(
                                key = sg.optString("key"),
                                skuName = sg.optString("sku_name"),
                                kind = sg.optString("kind"),
                                start = sg.optLong("start", 0L),
                                end = sg.optLong("end", 0L),
                                valid = sg.optBoolean("valid", false),
                                state = sg.optString("state", ""),
                            )
                        }
                    }
                    EntSourceView(
                        app = o.optString("app"),
                        expiry = o.optLong("expiry", 0L),
                        valid = o.optBoolean("valid", false),
                        segments = segs,
                    )
                }
            }.getOrElse {
                Log.w(TAG, "entitlementsView failed: ${it.message}")
                null
            }
        }

    /** 单码只读校验：刷新 receipt 与绑定标记；返回绑定态快照。分派口径见 refreshOnStart。 */
    private suspend fun checkKeyOnce(
        context: Context,
        p: android.content.SharedPreferences,
        key: String,
    ): BindingInfo {
        // 三元组字段（2026-11-24）：binding-check 是服务端补锚的唯一自动修复点之一，
        // 必须带 device_name+drm_id 才会进 strict（缺一回落 legacy，本机身份不上报）。
        val body = bodyWithIdentity(context, mapOf("key" to key, "device_id" to deviceId(context)))
        val r = postAuth(context, "/api/binding-check", body)
        when (r) {
            is AuthResult.Success -> {
                persist(context, key, r)
                setBindingMark(p, key, null)
            }
            is AuthResult.Failure -> {
                Log.i(TAG, "binding check $key -> ${r.errCode ?: "no-answer"}: ${r.userMessage}")
                // D-07 锚刷新：结构化应答（errCode 非空）=真实服务端响应；no-answer
                // （网络异常）不刷——宽限窗口从最近确认起算。审查 I-3：ERR_SIG_VERIFY/
                // ERR_RESP_PARSE 是本地生成的错误码（篡改/伪造响应也算「确认」与防
                // 逃逸目的相反），排除。
                if (r.errCode != null && r.errCode != ERR_SIG_VERIFY && r.errCode != ERR_RESP_PARSE) {
                    touchServerConfirm(p, effectiveNowSeconds(p))
                }
                when (r.errCode) {
                    "expired" -> {
                        invalidateStateCache()
                        // expired+released=被融合 auto-release/解绑失效码（服务端整码清空+
                        // 解绑，试用全折/跨源换码场景）：本地 receipt 停留旧值致码卡假
                        // 「生效中」（2026-11-04 拾音实测「试用码已融合仍显示生效」根因）
                        // ——清 receipt 对齐孤儿清理语义（trial/正价统一）；「过期但在绑」
                        // 正价码 released=false 保留置灰展示，三态模型口径不变
                        if (r.released) {
                            Log.i(TAG, "binding check $key -> expired+released (absorbed) -> clearKey")
                            clearKey(context, key)
                        }
                    }
                    "device_bound_other" -> {
                        // 非本机占用→清本地记录（2026-11-26 拍板，推翻 2026-11-04「停权
                        // 保留+绑定本机按钮」旧口径）：解绑三元组闸+面板实体过滤后，码
                        // 与本机无关即与用户无关——码卡连带「绑定本机」入口一并消失，
                        // 克隆群残留自动清干净。重绑=重新输码或客服（清记录不影响权益，
                        // 服务端是权益唯一事实源）；代价=被盗码受害者无「被占」提示，
                        // 已拍板接受。clearKey 含 mark 清理（releaseDeviceEx 同款语义）。
                        Log.i(TAG, "binding check $key -> bound_other -> clearKey")
                        clearKey(context, key)
                        invalidateStateCache()
                    }
                    "not_bound" -> {
                        setBindingMark(p, key, BINDING_MARK_UNBOUND)
                        invalidateStateCache()
                    }
                    // 人工收权/数据异常：凭证不可恢复，清本地（与三态停权不同——码号一并消失）
                    "revoked", "invalid_key" -> clearKey(context, key)
                    else -> Unit // rate_limited/internal/网络失败等：离线宽限保留
                }
            }
        }
        val devices = when (r) {
            is AuthResult.Success -> r.devices
            is AuthResult.Failure -> r.devices
        }
        return BindingInfo(bindingMarks(p)[key], devices)
    }

    /**
     * 重装自动恢复（2026-09 拍板）：本机无有效权益时按 device_id 从后端找回「仍生效、绑定
     * 本机」的激活码，并静默重建本地 receipt（与正常激活同构，含 MAC + 权益缓存失效）。
     * 已有有效权益 / 无绑定 / 网络失败均静默返回 false，不打扰用户。
     */
    suspend fun restoreFromDevice(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (current(context) is State.Active) return@withContext false
        runCatching {
            val did = deviceId(context)
            // 三元组参数（2026-11-24）：服务端 restore 用「参数是否存在」判 strict，
            // 空值也必须带（&device_name=&drm_id=）；否则回落 legacy 会把同 device_id
            // 其他机器的码也返回（串码面）。URL 构造抽 restoreUrl 供 JVM 单测锁定。
            // GET 三元组单源（审查 S-1 2026-11-26）：URL query 与签名串共用同组取值
            // （防两处口径漂移→验签过但归属错位）
            // v1.8.5 新增 ssaid_anchor/drm_level 两参不入 GET 签名规范串（restore
            // 新参数不受安装签名保护=§6.3 已登记限制）；三元组三键仍与签名串同源
            val model = android.os.Build.MODEL ?: ""
            val (drm, lvl) = drmProbe(context)
            val conn = URL(
                restoreUrl(ActivationSdk.apiBase, did, model, drm, stableDeviceId(context), lvl)
            ).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.requestMethod = "GET"
            conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
            conn.setRequestProperty("X-Product", ActivationSdk.productId)   // X-Product 通道（批次2，v1.2）
            // 安装实例签名（同机判定实体化 §8.2）：restore 是 GET——三元组在 query，
            // body 按空串哈希、path 不含查询串；异常=不带头永不拒（§8.4）
            for ((k, v) in InstallationSigner.sign(
                context, did, model, drm,
                "GET", "/api/restore", null,
            )) {
                conn.setRequestProperty(k, v)
            }
            val code = conn.responseCode
            val respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code != 200) {
                // 2026-11-24 审查 S-3：P2 后 strict 三元组会让「有码但被过滤」成为新的
                // 空结果成因，至少留一行可区分的日志（不带机型/锚值，避免敏感信息入日志）。
                Log.i(TAG, "restore -> $code")
                return@runCatching false
            }
            val arr = JSONObject(respBody).optJSONArray("keys") ?: return@runCatching false
            var restored = false
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val keyId = o.optString("key_id", "").ifBlank { continue }
                val exps = o.optJSONObject("expiries") ?: continue
                val expiries = exps.keys().asSequence().associateWith { exps.getLong(it) }
                if (expiries.isEmpty()) continue
                val ent = Entitlement(
                    keyId = keyId,
                    expiries = expiries,
                    tier = o.optString("tier", ""),
                    deviceLimit = o.optInt("device_limit", 1),
                    // restore keys 项同构下发（组1 块3：restore 链是试用重装主路径，
                    // 漏发则欢迎通知静默丢失——平台已复用 activationResp 单点覆盖）
                    kind = o.optString("entitlement_kind", ""),
                )
                persist(context, keyId, AuthResult.Success(ent))
                restored = true
            }
            // 权益变化事件（2026-10-14 拍板）：restore 找回成功即通知宿主（常驻席弹
            // 「已恢复本机激活」toast、生命周期席刷状态行）——restore 改由 claim 409
            // 分支接管后的唯一触发点
            if (restored) {
                // 正价重装零弹窗（2026-10-14 拍板）：找回即撤销试用资格待弹标志——
                // 恢复出权益的设备不是「首启试用」受众；不置 welcomed（资格语义上
                // 从未弹过），后续 hasReceipts 锚同样防重置
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(K_TRIAL_PENDING, false).apply()
                notifyEntitlementChanged(EntitlementChange.RESTORED)
            } else {
                // 0 命中（2026-11-24）：可能确实无在绑码，也可能是 strict 三元组把本机
                // 空锚/漂移行过滤掉了——两者用户表现相同（无自动恢复），日志留可分辨点。
                Log.i(TAG, "restore hit 0 keys (no active binding or strict triple mismatch)")
            }
            restored
        }.getOrElse {
            Log.w(TAG, "restoreFromDevice failed: ${it.message}")
            false
        }
    }

    /** 权益变化订阅（2026-10-14 时序重梳拍板）：claim 成功 / restore 找回即回调，
     *  宿主刷新状态行（事件驱动替代 30s tick 轮询消费）。列表注册而非单槽——
     *  Application 常驻席（restore toast）与首页生命周期席（刷 UI）并存；生命周期席
     *  onStart 注册 / onStop 注销防泄漏，错过回调由 onResume 全量刷兜底。
     *  回调在 SDK IO 线程触发，实现方自行切主线程。
     *  2026-11-04 补齐 ACTIVATED/CLEARED：手动激活/续费成功与本地清码（被融合/
     *  吊销/无效）此前不发事件，首页横幅与码卡列表滞留旧态直到重进页。 */
    enum class EntitlementChange { CLAIMED, RESTORED, ACTIVATED, CLEARED }

    private val entitlementListeners =
        java.util.concurrent.CopyOnWriteArrayList<(EntitlementChange) -> Unit>()

    fun registerEntitlementListener(l: (EntitlementChange) -> Unit) {
        entitlementListeners.add(l)
    }

    fun unregisterEntitlementListener(l: (EntitlementChange) -> Unit) {
        entitlementListeners.remove(l)
    }

    // internal（模块内）：单测直接断言触发语义（组1 块4）；对宿主不可见
    internal fun notifyEntitlementChanged(change: EntitlementChange) {
        Log.i(TAG, "entitlementChanged: $change listeners=${entitlementListeners.size}")
        invalidateStateCache()
        for (l in entitlementListeners) runCatching { l(change) }
    }

    // 监听器快照（组1 块4 测试面）：纯 JVM 断言注册/注销语义
    internal fun listenerCountForTest(): Int = entitlementListeners.size

    /**
     * 首启资格待弹前置判定（2026-10-14 拍板，审查 I-1 修订）：Application onCreate
     * 主线程同步调用，必须先于任何 claim 网络请求——「receipts 空」锚会被 claim 落库
     * 污染（网络 1~2s 即 persist，慢机型首帧晚于此 → 漏弹竞态），判定收拢在发起前零竞态。
     * DONE（购买墙=曾试用过期）不置——资格语义对这类设备是虚假承诺（拍板：接受静默）。
     */
    fun markTrialWelcomePendingIfEligible(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val welcomed = p.getBoolean(K_TRIAL_WELCOMED, false)
        val pending = p.getBoolean(K_TRIAL_PENDING, false)
        val done = p.getBoolean(K_TRIAL_DONE, false)
        val hasReceipts = receiptsMap(p).isNotEmpty()
        Log.i(TAG, "welcomePending check: welcomed=$welcomed pending=$pending done=$done hasReceipts=$hasReceipts")
        if (welcomed || pending || done || hasReceipts) return
        p.edit().putBoolean(K_TRIAL_PENDING, true).apply()
        Log.i(TAG, "welcomePending -> SET")
    }

    /**
     * 消费资格待弹标志（2026-10-14 晚拍板，结果驱动弹/用户 grilling 定稿）：资格卡语义
     * 从「首启告知」改为「试用发放成功通知」——仅当试用真实生效（Active 且 tier=试用）
     * 才消费+弹。正价 Active（restore 恢复，RESTORED 已清 pending）、购买墙（done）、
     * 未激活（claim 在途/弱网失败）一律保留 pending 不弹：正价零误弹、文案永真、弱网
     * 待弹标志保留待下次冷启动 claim 成功后补弹。调用时机两入口：首页 onResume（补判）
     * + CLAIMED 回调（快网 claim 早于首帧，宿主 listener 触发）。展示即清（弹一次）。
     */
    fun consumeTrialWelcome(context: Context): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pending = p.getBoolean(K_TRIAL_PENDING, false)
        Log.i(TAG, "welcomeConsume: pending=$pending")
        if (!pending) return false
        val st = current(context)
        // kind 语义化判定（组1 块4）：服务端 entitlement_kind 优先，缺失回落 tier 比对过渡
        val show = st is State.Active && st.e.isTrial()
        Log.i(TAG, "welcomeConsume: state=${st.javaClass.simpleName} -> show=$show")
        if (show) {
            p.edit().putBoolean(K_TRIAL_PENDING, false).putBoolean(K_TRIAL_WELCOMED, true).apply()
        }
        return show
    }

    /** 全部激活码条目（多码）：key → 各自 Entitlement（KeyInfoSheet 展示用） */
    fun keyEntries(context: Context): List<Pair<String, Entitlement>> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return receiptsMap(p).mapNotNull { (key, rcpt) ->
            parseReceipt(rcpt)?.let { key to it }
        }
    }

    /** 本机是否已持有该码（归一化 + 停权标记例外，与 [activateOrRedeem] 的本地查重
     *  完全同口径）：自动激活/订单页派生「已激活」态复用，避免第二份实现。
     *  2026-11-23 订单自动激活批。 */
    fun isCodeActivatedLocally(context: Context, input: String): Boolean {
        val code = input.trim().uppercase().replace(" ", "")
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return receiptsMap(p).containsKey(code) && bindingMarks(p)[code] == null
    }

    // ---- T4 件5 编排层：真值/选主单源入口（bridge 每键真值下发与 Worker 遮蔽
    // 消费方迁移的 SDK 面；cfg 单源 ActivationSdk.entitlementConfig，净屏默认空配置）----

    /** 每码真值视图：原始 expiries + 遮蔽后视图 + 每键 valid 标记（真值判定语义单源，
     *  消费方不再自算时间比较——时钟口径随 effectiveNowSeconds 统一） */
    data class EntryTruth(
        val keyId: String,
        val ent: Entitlement,
        val masked: Entitlement,
        val validKeys: Set<String>,
    )

    /** 选主结果（码卡主行新语义，审查 I-E；横幅归因/Worker 通知不切换） */
    data class Primary(val keyId: String, val ent: Entitlement)

    fun entryTruths(context: Context): List<EntryTruth> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val entries = keyEntries(context)
        val allApps = buildMap { entries.forEach { (_, ent) -> putAll(ent.expiries) } }
        val now = graceAwareNow(p)
        val cfg = ActivationSdk.entitlementConfig
        return entries.map { (key, ent) ->
            val maskedExp = maskApps(ent.expiries, allApps, now, cfg)
            EntryTruth(
                keyId = key,
                ent = ent,
                masked = ent.copy(expiries = maskedExp),
                validKeys = ent.expiries.filterValues { validAt(it, now) }.keys,
            )
        }
    }

    fun primarySelection(context: Context): Primary? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pick = pickPrimary(keyEntries(context), graceAwareNow(p), ActivationSdk.entitlementConfig)
        return pick?.let { Primary(it.first, it.second) }
    }

    /** 通知面编排（T4 件5；到期提醒 Worker 消费）：遮蔽后 merged 到期表 + SDK 判定
     *  钟秒值。遮蔽/键真值/时钟口径（effectiveNowSeconds，回拨防护）全 SDK 单源——
     *  调用方只做窗口算术与去重，不再自算时间比较（原裸系统钟分叉消解，拍板 #7）。
     *  无权益返回空表（now 仍给判定钟，调用方循环空转）。 */
    fun maskedMerged(context: Context): Pair<Map<String, Long>, Long> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = graceAwareNow(p)
        val st = current(context)
        val ent = (st as? State.Active)?.e ?: (st as? State.Expired)?.e ?: return Pair(emptyMap(), now)
        return Pair(maskApps(ent.expiries, ent.expiries, now, ActivationSdk.entitlementConfig), now)
    }

    /** 混合态收口判定（通知面②）：本键已过期但存在其他键有效 → true。
     *  原 Worker 内联「expiries.any { k != app && valid }」式的 SDK 单源代理。 */
    fun hasOtherValidKey(apps: Map<String, Long>, excludeApp: String, nowSec: Long): Boolean =
        anyActive(apps, nowSec, excludeApp)

    /** merged 每键真值视图（T4 件7 bridge getState 下发单源）：多码合并表的
     *  原始到期/遮蔽视图/每键 validAt——RN 展示层不自算时间比较（拍板 #2/#7）。
     *  Unactivated 返回 null。 */
    data class MergedTruth(
        val expiries: Map<String, Long>,
        val masked: Map<String, Long>,
        val valid: Map<String, Boolean>,
        val nowSec: Long,
    )

    fun mergedTruth(context: Context): MergedTruth? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = graceAwareNow(p)
        val st = current(context)
        val ent = (st as? State.Active)?.e ?: (st as? State.Expired)?.e ?: return null
        val masked = maskApps(ent.expiries, ent.expiries, now, ActivationSdk.entitlementConfig)
        val valid = ent.expiries.mapValues { (_, v) -> validAt(v, now) }
        return MergedTruth(ent.expiries, masked, valid, now)
    }

    /**
     * 首启免费试用 claim（2026-10-13 拍板，方案 docs/首启免费试用3天实施方案-v1.md）：
     * 调用契约=restoreFromDevice 先行且未恢复出权益、本地 State==Unactivated
     * （Expired 不 claim 直面购买墙；正价重装由 restore 接管不会走到这里）。
     * 服务端幂等：双锚（device_id/drm_id）命中返原码——拿到码走 activateOrRedeem
     * 复用现有激活全链（验签/绑定），App 不加试用状态机。
     * 失败静默重试（指数退避；请求前先记时间防 429 风暴）；命中原码且已过期
     * （激活返回 expired）→ 标记 DONE 不再空转。返回 true=试用已就绪（Active）。
     */
    suspend fun claimTrial(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (!tryBeginClaim()) return@withContext false
        try {
            claimTrialImpl(context)
        } finally {
            endClaim()
        }
    }

    // 退避判定 seam（组1 块4 测试面）：纯函数化，claimTrialImpl 编排消费——
    // 序列=现状锁定（2026-10-13/14 拍板，非指数退避+jitter 惯例，调整须先对标）。
    internal fun trialBackoffMs(fails: Int): Long =
        TRIAL_BACKOFF_MS[fails.coerceAtMost(TRIAL_BACKOFF_MS.size - 1)]

    internal fun shouldAttemptTrialAt(fails: Int, lastAt: Long, nowMs: Long): Boolean =
        lastAt <= 0L || nowMs - lastAt >= trialBackoffMs(fails)

    // DONE 锁 TTL 判定 seam（2026-11-27，纯函数测试面）：doneAt<=0=旧版落锁无时间戳，
    // 保守视为仍在锁内（升级用户下一轮 expired 落锁补写后才进入 TTL 生命周期）
    internal fun shouldRetryDoneLock(doneAt: Long, nowMs: Long): Boolean =
        // doneAt=0（旧版事故期残留、无时间戳）复议（App 端审查 S-10，2026-11-28 拍板
        // 「全部修复」）：原保守不放行存在永锁死结——锁死态到不了 expired 重落锁路径，
        // 补写不可达。放行一次自愈：最坏=一次 claim 返 expired 后带时间戳重新落锁进入
        // 正常 TTL 循环；防薅不受影响（一人一次闸在服务端幂等层）。
        doneAt <= 0L || nowMs - doneAt >= TRIAL_DONE_TTL_MS

    // 权益真值判定 seam（T4 件3/件5，2026-11-04：语义向量锁定的纯函数化——
    // 向量=tests/entitlement-vectors.json，跨仓语义契约锁，方案件3/件5）。
    // 先导批=现状谓词原样搬家（computeCurrent/isEntitled 改调本 seam，零行为变化）；
    // 收编批=断言对象即本层，masking/primary 段随本批启用（向量同步补段）。
    /** 单值真值：0=永久；到期在未（>nowSec）有效；否则过期（负值/脏值由调用方上游解析兜底） */
    internal fun validAt(exp: Long, nowSec: Long): Boolean =
        // D-07 审查 I-2（2026-11-25 批 3）：grace 超窗时钟（GRACE_EXPIRED_NOW 哨兵）下
        // 永久权益（exp==0）同样判失效——「断网超窗全部失效」含永久形态，防逃逸
        nowSec != GRACE_EXPIRED_NOW && (exp == 0L || exp > nowSec)

    /** 聚合视角：任一 app 真值即 active（多码合并表 any 语义，computeCurrent 同款）；
     *  excludeApp=排除指定键（Worker 混合态收口「排除本键」消费，审查 S3） */
    internal fun anyActive(apps: Map<String, Long>, nowSec: Long, excludeApp: String? = null): Boolean =
        apps.any { (k, v) -> k != excludeApp && validAt(v, nowSec) }

    /** 跨码聚合（2026-11-07 归属退役，grilling D1/D2 拍板；三席审 I-3 选型=纯函数
     *  seam）：每 app 取全部候选码的真实可用截止——任一码 0（永久）→ 0（永久优先）；
     *  否则 max（relay 段接力保证段链连续，聚合值=paid-through，receipt 的 exps 天然
     *  含本码排队段聚合）。与服务端 segAgg（relay.go:46）同语义；与归属顺序无关
     *  （乱序不变）。停权排除（bindingMarks）在调用方 anchored 构建处，本函数上游。
     *  向量=entitlement-vectors.json aggregate-merged 段（JUnit 两侧镜像消费）。 */
    internal fun mergeExpiries(entries: List<Pair<String, Entitlement>>): Map<String, Long> {
        val merged = HashMap<String, Long>()
        for ((_, ent) in entries) {
            for ((app, exp) in ent.expiries) {
                val cur = merged[app]
                merged[app] = when {
                    cur == null -> exp
                    cur == 0L || exp == 0L -> 0L // 任一永久 → 永久（segAgg 同口径）
                    exp > cur -> exp
                    else -> cur
                }
            }
        }
        return merged
    }

    /** 遮蔽（T4 件5 通用兜底机制）：cfg.fallbackApp 在全局聚合表 allApps 中有效 →
     *  apps 键集被遮（只留 fallbackApp 键）；兜底未配置/无效 → 原样返回。
     *  现状对应：Worker 通知遍历「app!=shiyin && shiyinExp 有效 → continue」（拾音
     *  消费方迁移后走本函数，净屏 cfg 默认空=恒原样）。 */
    internal fun maskApps(
        apps: Map<String, Long>,
        allApps: Map<String, Long>,
        nowSec: Long,
        cfg: EntitlementConfig,
    ): Map<String, Long> {
        val fb = cfg.fallbackApp ?: return apps
        val fbExp = allApps[fb] ?: return apps
        if (!validAt(fbExp, nowSec)) return apps
        return apps.filterKeys { it == fb }
    }

    /** 选主（T4 件5 **新增语义**——码卡主行规则，向量 primary 段锁定；横幅归因/
     *  Worker 通知不切换，审查 I-E 边界）：候选=遮蔽后仍任一键有效的码；排序=
     *  ①含永久键优先 ②最快到期优先（无永久键时取最早到期）③同值按入参序。
     *  无候选返回 null。 */
    internal fun pickPrimary(
        entries: List<Pair<String, Entitlement>>,
        nowSec: Long,
        cfg: EntitlementConfig,
    ): Pair<String, Entitlement>? {
        // 全局聚合表循环外单次构建（T4 代码审 S5：原 lambda 内逐候选重算 O(n²)）
        val allApps = allAppsOf(entries)
        val candidates = entries.mapNotNull { (k, ent) ->
            val masked = maskApps(ent.expiries, allApps, nowSec, cfg)
            if (anyActive(masked, nowSec)) k to ent.copy(expiries = masked) else null
        }
        return candidates.minWithOrNull(
            compareBy(
                { if (it.second.expiries.values.any { v -> v == 0L }) 0L else 1L },
                // 次键=非 0 值最早到期；纯永久码（仅 0 值）MAX_VALUE——双永久 tie-break
                // 回落入参序（向量 P7 锁定；带过期键的码此键胜出=向量 P8 锁定，语义审 S8）
                { it.second.expiries.values.filter { v -> v != 0L }.minOrNull() ?: Long.MAX_VALUE },
            ),
        )
    }

    private fun allAppsOf(entries: List<Pair<String, Entitlement>>): Map<String, Long> =
        buildMap { entries.forEach { (_, ent) -> putAll(ent.expiries) } }

    /** primary 存储单源重算（B4-4 选主归一）：全量码候选走 [pickPrimary]（永久
     *  优先→最快到期优先→稳定 tie-break）——persist/clearKey 写点统一消费本函数，
     *  读侧 primarySelection 同规则，展示与存储不再分叉。无有效候选回落空串。 */
    private fun recomputePrimary(
        rcpts: Map<String, String>,
        nowSec: Long,
    ): String = pickPrimary(
        rcpts.mapNotNull { (k, j) -> parseReceipt(j)?.let { k to it } },
        nowSec, ActivationSdk.entitlementConfig,
    )?.first.orEmpty()

    // 409 分派 seam：trial_has_license（正价重装）与 trial_pending（硬件锚 r11
    // §5.3-2：待裁决不发新码——自己的码在找回里照常可见，导航 restore=「去找回」，
    // 人工裁决后重试）同语义导航 restore（审查 S9：防未来 409 增义被误判「本机已有
    // 权益」白跑 restore）
    internal fun trial409WantsRestore(body: String): Boolean =
        runCatching { JSONObject(body).optString("error") }.getOrDefault("").let {
            it == "trial_has_license" || it == "trial_pending"
        }

    // trial409IsDeviceMismatch 已删（2026-11-25 批 3，trial_device_mismatch 三端
    // 死面撤除：平台 D-10 撤保守拦截后该 409 全仓零产生点——平台 handler 409 出口
    // 与 golden 行同批撤）。

    private suspend fun claimTrialImpl(context: Context): Boolean = withContext(Dispatchers.IO) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // DONE 锁带 TTL（2026-11-27 拍板）：TTL 内短路不变；到期放行重试（服务端修复
        // 后自愈通道）。无时间戳的旧版残留锁保守不放行（见 shouldRetryDoneLock 注）。
        if (p.getBoolean(K_TRIAL_DONE, false) &&
            !shouldRetryDoneLock(p.getLong(K_TRIAL_DONE_AT, 0L), System.currentTimeMillis())
        ) return@withContext false
        if (current(context) !is State.Unactivated) return@withContext false
        val fails = p.getInt(K_TRIAL_FAILS, 0)
        val last = p.getLong(K_TRIAL_LAST, 0L)
        val nowMs = System.currentTimeMillis()
        if (!shouldAttemptTrialAt(fails, last, nowMs)) {
            return@withContext false
        }
        p.edit().putLong(K_TRIAL_LAST, nowMs).apply()
        // 请求即收状态码与响应体。2026-10-14 claim 先行编排：409 trial_has_license=
        // 设备有仍生效绑定（正价重装）→ restore 接管；其余非 200（限流/关断/发放量
        // 熔断/版本门槛）静默退避重试。disconnect 入 try/finally（审查 S4：异常路径
        // 不泄漏连接）。claimBody 提到外层（三席审查 I-2 接线：验签失败走
        // verifyFailRecovery 备域重放复用同一请求体，防双份形状漂移）
        // 三元组身份单源（2026-11-24 审查 S-1）：claim 与 activate/巡检同口径，
        // 避免 Build.MODEL 为空时 JSONObject(Map) 删键导致回落 legacy。
        val claimBody = bodyWithIdentity(context, mapOf("device_id" to deviceId(context)))
        val resp: Pair<Int, String>? = runCatching {
            val conn = URL(ActivationSdk.apiBase.trimEnd('/') + "/api/trial-claim").openConnection() as HttpURLConnection
            val code: Int
            val respBody: String
            try {
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.doOutput = true
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
                conn.setRequestProperty("X-Product", ActivationSdk.productId)
                // 安装实例签名（同机判定实体化 §8.2；异常=不带头永不拒，§8.4）
                for ((k, v) in InstallationSigner.signForBody(context, claimBody, "POST", "/api/trial-claim")) {
                    conn.setRequestProperty(k, v)
                }
                conn.outputStream.use { it.write(claimBody.toString().toByteArray(Charsets.UTF_8)) }
                code = conn.responseCode
                respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
            } finally {
                conn.disconnect()
            }
            code to respBody
        }.getOrElse {
            Log.w(TAG, "claimTrial failed: ${it.message}")
            null
        }
        if (resp == null) {
            p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
            return@withContext false
        }
        val (code, respBody) = resp
        if (code == 409) {
            // 正价重装导航（审查 I-6）：restore 找回；失败不计 fails——付费用户权益
            // 恢复不被试用退避拉长（restore 保持每次冷启动重试，同旧行为）。
            if (trial409WantsRestore(respBody)) return@withContext restoreFromDevice(context)
            // trial_device_mismatch 409 分支已删（2026-11-25 批 3 三端死面撤除）。
            // 409 现两语义均由 trial409WantsRestore 承接：trial_has_license（正价
            // 重装）/ trial_pending（硬件锚 r11 §5.3-2 待裁决——服务端 anchor 开关
            // 打开后才可达；App 无需区分，同为「去找回」导航）。
            Log.i(TAG, "trial claim 409 unexpected")
            p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
            return@withContext false
        }
        if (code != 200) {
            Log.i(TAG, "trial claim -> $code: ${respBody.take(200)}")
            p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
            return@withContext false
        }
        val root = runCatching { JSONObject(respBody) }.getOrNull()
        // claim 即激活（2026-10-14 拍板①）：新发路径响应同构 activationResp 带 receipt，
        // 验签落库直达 Active（复用 postAuth 验签解析管道）；hit（重装/重复 claim，原码
        // 时效未知）与老服务端无 receipt 字段 → 回退 /activate 两跳（expired 信号走购买墙）
        if (root?.has("receipt") == true) {
            return@withContext when (val r = parseActivationResp(root)) {
                is AuthResult.Success -> {
                    persist(context, r.e.keyId, r)
                    p.edit().putInt(K_TRIAL_FAILS, 0).putLong(K_TRIAL_LAST, 0L).putBoolean(K_TRIAL_DONE, false).remove(K_TRIAL_DONE_AT).apply()
                    notifyEntitlementChanged(EntitlementChange.CLAIMED)
                    true
                }
                is AuthResult.Failure -> {
                    // 本地校验失败（验签/解析）：走激活族公共编排（备域重放+限频诊断，
                    // 三席审查 I-2 接线——trial 为新装设备首发撞墙点，排查定案的
                    // JP-JFXRM 即「trial 200 后重领 409」形态）；仍失败计退避重试
                    when (val recovered = verifyFailRecovery(context, r, "/api/trial-claim", claimBody)) {
                        is AuthResult.Success -> {
                            persist(context, recovered.e.keyId, recovered)
                            p.edit().putInt(K_TRIAL_FAILS, 0).putLong(K_TRIAL_LAST, 0L).putBoolean(K_TRIAL_DONE, false).remove(K_TRIAL_DONE_AT).apply()
                            notifyEntitlementChanged(EntitlementChange.CLAIMED)
                            true
                        }
                        is AuthResult.Failure -> {
                            p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
                            false
                        }
                    }
                }
            }
        }
        val ok = root?.optString("key_id", "")?.takeIf { it.isNotBlank() }
        if (ok == null) {
            p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
            return@withContext false
        }
        // 本机已持有该码 receipt（claim 幂等返原码的本地分支）：跳过 activate 直接看
        // 本地态；非 Active（receipt 半损坏边缘）计一次失败让退避升级，防分钟级空转
        // 只靠服务端限流收敛（审查 S2）
        if (receiptsMap(p).containsKey(ok)) {
            invalidateStateCache()
            val active = current(context) is State.Active
            if (!active) p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
            return@withContext active
        }
        // userInitiated=false（App 端审查 I-1，两席收敛）：本调用是 claim 200 带
        // key_id、本地无 receipt 的「两跳 /activate」自动回退链（资格弹卡/购买墙自动
        // 驱动）——426 时静默走退避，不弹全屏强更页（触发面拍板：后台/静默路径不触发）
        return@withContext when (val r = activateOrRedeem(context, ok, userInitiated = false)) {
            is AuthResult.Success -> {
                p.edit().putInt(K_TRIAL_FAILS, 0).putLong(K_TRIAL_LAST, 0L).putBoolean(K_TRIAL_DONE, false).remove(K_TRIAL_DONE_AT).apply()
                notifyEntitlementChanged(EntitlementChange.CLAIMED)
                true
            }
            is AuthResult.Failure -> {
                if (r.errCode == "expired") {
                    // 命中原码已过期：购买墙态，服务端每次都会返同一张码，不再空转
                    // （TTL 到期会放行重试一次，见 shouldRetryDoneLock）。顺手清待弹
                    // 标志（2026-10-14 结果驱动弹：done=永不可能再有「试用已生效」，
                    // pending 滞留无意义，防脏态）。落锁时刻同批写入（TTL 判定锚）
                    p.edit().putBoolean(K_TRIAL_DONE, true)
                        .putLong(K_TRIAL_DONE_AT, System.currentTimeMillis())
                        .remove(K_TRIAL_PENDING).apply()
                } else {
                    p.edit().putInt(K_TRIAL_FAILS, fails + 1).apply()
                }
                false
            }
        }
    }

    fun clear(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // macLock（2026-11-23 自动激活并发批）：与 persist/clearKey 同锁，防并发
        // persist 在 clear 之后把刚清空的 receipts「复活」
        synchronized(macLock) {
            p.edit()
                .remove(K_RECEIPT).remove(K_LICENSE_KEY).remove(K_APP_KEYS).remove(K_RECEIPTS)
                .remove(K_RELAY_MODE)
                .remove(K_KEY_BINDING)
                .remove(K_PRIMARY).remove(K_LAST_SEEN).remove(K_MAC)
                .remove(K_TRIAL_FAILS).remove(K_TRIAL_LAST).remove(K_TRIAL_DONE).remove(K_TRIAL_DONE_AT)
                .remove(K_TRIAL_PENDING).remove(K_TRIAL_WELCOMED)
                // "trial_just_started"：K_TRIAL_JUST_STARTED 已退役（2026-10-14 时序重梳），
                // 升级用户 SP 残留清理
                .remove("trial_just_started").apply()
        }
        invalidateStateCache()
    }

    /** 清除单个 key（多码模型：移除该 key receipt）。归属映射维护 2026-11-07 退役
     *  （grilling D3+三席审 I-1）：原「receipt+其归属 app 条目」双写与 relay 解绑拆回的
     *  归属重指向（v2.4 批3 clearKeyInternal/relay_aggs 消费）随 computeCurrent 跨码
     *  聚合一并退役——重指向的防护对象（computeCurrent 归属过滤）已不存在，聚合天然
     *  含剩余码。实际移除即发 CLEARED 事件（2026-11-04）：被融合清码/吊销/无效与巡检
     *  discovered 清码统一通知宿主收敛界面（首页横幅/码卡列表此前滞留到重进页）；
     *  未移除（码不存在）早退不发 */
    fun clearKey(context: Context, key: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // macLock（2026-11-23）：读 receipts 也进锁——原实现读在锁外，自动激活与
        // fused-key 清理/巡检/CLEARED 并发时可能整段回写覆盖丢 receipt
        synchronized(macLock) {
            val rcpts = receiptsMap(p).toMutableMap()
            if (rcpts.remove(key) == null) return
            setBindingMark(p, key, null)
            p.edit().putString(K_RECEIPTS, JSONObject(rcpts).toString()).apply()
            if (storedKey(context) == key) {
                // 选主归一（B4-4）：回落走 pickPrimary 重算（原 firstOrNull=入参序）
                p.edit().putString(K_PRIMARY, recomputePrimary(rcpts, effectiveNowSeconds(p))).apply()
            }
            writeStateMac(p)
        }
        notifyEntitlementChanged(EntitlementChange.CLEARED)
    }

    /** 解绑指定 key 的本机设备（多码模型：KeyInfoSheet 指定码解绑）；成功后清除该
     *  key 本地权益，激活码可在新设备重新激活（用户侧每自然月限 1 次，服务端控制；
     *  2026-11-18 口径由 30 天滚动窗改自然月）。
     *  体验卡（trial7/trial3）除外：服务端禁止自助解绑（一码一用锁首绑设备，
     *  2026-10-24），仅管理台客诉通道可解。
     *  v1.4：委托 releaseDeviceEx（行为等价；有意差异两处=①网络异常 message 为 null 时
     *  补「网络异常」兜底文案（旧版此路径 message=null）②release_limit 文案随窗口演进
     *  逐次对齐（2026-11-03 滚动窗 4176cbf→2026-11-18 自然月），其余文案逐字不变） */
    suspend fun releaseDevice(context: Context, keyOverride: String? = null): Result<Unit> {
        val r = releaseDeviceEx(context, keyOverride)
        return if (r.ok) Result.success(Unit) else Result.failure(IllegalStateException(r.userMessage))
    }

    /** 结构化解绑本机（v1.4）：成功路径与旧 releaseDevice 完全一致（含 clearKey 清
     *  receipt+mark+primary 迁移）；失败给 errCode（not_bound/trial_no_release/
     *  release_limit/release_mismatch/null）+中文原文双通道。
     *  三元组（2026-11-26 解绑三元组闸）：bodyWithIdentity 单源补 device_name/drm_id
     *  两键（服务端「行有锚强制同机」校验依赖请求三元组；不带=legacy 形状对有锚行
     *  恒 release_mismatch）。按 2026-11-26 三席审查 I-B 拍板：不加安装签名头。 */
    suspend fun releaseDeviceEx(context: Context, keyOverride: String? = null): ReleaseOutcome =
        withContext(Dispatchers.IO) {
            runCatching {
                val key = keyOverride ?: storedKey(context)
                check(key.isNotEmpty()) { "本机未开通会员，无需解绑" }
                val body = bodyWithIdentity(context, mapOf("key" to key, "device_id" to deviceId(context)))
                val conn = URL(ActivationSdk.apiBase.trimEnd('/') + "/device/release").openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.doOutput = true
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
                conn.setRequestProperty("X-Product", ActivationSdk.productId)   // X-Product 通道（批次2，v1.2）
                // 安装实例签名（2026-11-26 深夜拍板：仅审计不拒——服务端 release 不验签，
                // 头供 release-mismatch 审计记录请求方安装公钥指纹；Keystore 化专案
                // （密钥迁硬件+attestation）评估立项后升级为分层校验第 1 层）
                for ((k, v) in InstallationSigner.signForBody(context, body, "POST", "/device/release")) {
                    conn.setRequestProperty(k, v)
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code != 200) {
                    val err = runCatching { JSONObject(respBody).optString("error") }.getOrDefault("")
                    val errCode = releaseErrCode(err)
                    // 服务端确认限额用尽=事实回写本地月态（防本地记录丢失/重装漂移，
                    // App 前置拦截恢复准度；客服代解绑重置窗口场景由 App「仍要解绑」兜底）
                    if (errCode == ERR_RELEASE_LIMIT) markSelfReleaseMonth(context, key)
                    return@runCatching ReleaseOutcome(
                        ok = false,
                        errCode = errCode,
                        userMessage = releaseFailMessage(err, code, remote = false),
                    )
                }
                // relay_aggs 消费（v2.4 批3 归属重指向）2026-11-07 随归属退役删除：
                // 聚合天然含剩余码，重指向无防护对象可服务（服务端应答字段保留，旧客户端
                // 兼容不受影响）
                clearKey(context, key)
                markSelfReleaseMonth(context, key)
                ReleaseOutcome(ok = true, errCode = null, userMessage = "")
            }.fold(
                { it },
                { e ->
                    Log.w(TAG, "release failed: ${e.message}")
                    // check 短路文案（本机未开通会员…）与网络异常英文 message 均透传；null 补兜底
                    ReleaseOutcome(ok = false, errCode = null, userMessage = e.message ?: "网络异常，请稍后再试")
                },
            )
        }

    /**
     * 远程解绑他机占用（2026-08-27 设备管理面板）。
     *
     * **已退役（2026-11-26 拍板）**：「换绑=原机解绑」，远程解绑功能整体撤除——
     * 服务端解绑三元组闸上线后，本函数对有锚行恒 403 release_mismatch（请求三元组
     * 为调用方本机，与目标行不同机），无锚老行为过渡期宽松（随锚补齐收敛）。
     * 本函数冻结不改 body（三席审查 I-2 修订 A）：撤 UI 后零调用方，仅为二进制
     * 兼容保留；宿主不得新接此入口，换绑统一走原机自解或客服。
     * v1.4：委托 releaseRemoteEx（行为等价）。
     */
    @Deprecated(
        message = "远程解绑已退役（2026-11-26 拍板：换绑=原机解绑），有锚行恒 release_mismatch，勿新接",
        replaceWith = ReplaceWith("releaseDevice(context, key)"),
    )
    suspend fun releaseRemote(context: Context, key: String, targetDeviceId: String): String? {
        val r = releaseRemoteEx(context, key, targetDeviceId)
        return if (r.ok) null else r.userMessage
    }

    /** 结构化远程解绑（v1.4）：不清本地权益；失败 errCode+中文原文双通道。已随
     *  releaseRemote 一并退役（2026-11-26），body 冻结不改，详见上注。 */
    @Deprecated(
        message = "远程解绑已退役（2026-11-26 拍板：换绑=原机解绑），有锚行恒 release_mismatch，勿新接",
        replaceWith = ReplaceWith("releaseDeviceEx(context, key)"),
    )
    suspend fun releaseRemoteEx(context: Context, key: String, targetDeviceId: String): ReleaseOutcome =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject(mapOf("key" to key, "device_id" to targetDeviceId))
                val conn = URL(ActivationSdk.apiBase.trimEnd('/') + "/device/release").openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.doOutput = true
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
                conn.setRequestProperty("X-Product", ActivationSdk.productId)   // X-Product 通道（批次2，v1.2）
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code != 200) {
                    val err = runCatching { JSONObject(respBody).optString("error") }.getOrDefault("")
                    val errCode = releaseErrCode(err)
                    if (errCode == ERR_RELEASE_LIMIT) markSelfReleaseMonth(context, key)  // 同本机：服务端事实回写
                    return@runCatching ReleaseOutcome(
                        ok = false,
                        errCode = errCode,
                        userMessage = releaseFailMessage(err, code, remote = true),
                    )
                }
                markSelfReleaseMonth(context, key)
                ReleaseOutcome(ok = true, errCode = null, userMessage = "")
            }.fold(
                { it },
                { e ->
                    Log.w(TAG, "release remote failed: ${e.message}")
                    ReleaseOutcome(ok = false, errCode = null, userMessage = e.message ?: "网络异常，请稍后再试")
                },
            )
        }

    /** 本月是否已自助解绑过该码（2026-11-18 自然月口径；东八区当月 ym 比对）。
     *  本地记录仅做「快路径提示」非硬闸——服务端唯一事实源（客服代解绑不占自助
     *  额度/重装丢 SP 的漂移场景由宿主「仍要解绑」直连服务端兜底；服务端确认用尽
     *  时本 SDK 已在 release 失败分支事实回写）。
     *  public：净屏 App 消费；拾音 RN bridge 未暴露暂无调用方（挂账另批）。 */
    fun releasedThisMonth(context: Context, key: String): Boolean {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(K_LAST_RELEASE_YM + key, null) ?: return false
        return saved == releaseYmOf(System.currentTimeMillis())
    }

    /** 毫秒时刻 → 东八区年月（"yyyy-MM"；与服务端 monthStartUnix 同区，防改设备
     *  时区薅额度）。纯函数拆出=纯 JVM 可测（无 Robolectric 基建，SP 相关由真机冒烟盖）。 */
    internal fun releaseYmOf(epochMillis: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("GMT+08:00"))
        cal.timeInMillis = epochMillis
        return String.format("%04d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
    }

    private fun currentReleaseYm(): String = releaseYmOf(System.currentTimeMillis())

    /** 自助解绑成功（本机/远程）落当月记录；非权益数据不进 state MAC。 */
    private fun markSelfReleaseMonth(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(K_LAST_RELEASE_YM + key, currentReleaseYm()).apply()
    }

    /**
     * code-overlap 前置查询（⑥件②方案①净屏侧适配，2026-11-03）：输码激活前查新码
     * 源键与本机（device_id 在绑维度）在绑码源键的重叠集——非空=同源融合会发生（客户端
     * 弹精准融合确认），空=纯跨源/无在绑（服务端 mergeSameApp 跨 App 互不影响，无需
     * 确认）。返回 null=查询失败（网络/限流/版本门槛等），调用方保守回退粗触发确认框
     * （拾音同款形态；平台仓 sdk/android/INTEGRATIONS A-2）。code 归一与 activateOrRedeem
     * 同口径（服务端 normalizeKey 汇合兜底，客户端归一为防御性对齐，审查 S-2）。
     * 超时独立短档 5s/5s：确认前置的可选增强查询非关键路径（审查 I-2——主交易骨架
     * 15/15 各自独立计时最坏 30s 不适用；业界共识预检短超时+fallback）。
     * 方案 A（2026-11-03 v3 §九.1）注记：同产品有效 trial 在绑时服务端在数组末尾追加
     * 保留标记键 "trial"（trial.go TrialOverlapMarker，product_apps 录入已禁该字面量），
     * 本层纯字符串数组透传不感知语义——消费方（JingpingSheets describeOverlapSources）
     * 对标记键渲染「试用码」条款。跨仓契约：产品键集与 "trial" 互斥（INTEGRATIONS.md）。
     */
    suspend fun codeOverlap(context: Context, code: String): List<String>? =
        withContext(Dispatchers.IO) {
            runCatching {
                // body 构造置于 runCatching 内（代码审查 S-3：与两 Ex 函数骨架同构）
                // 三元组字段（2026-11-24）：overlap 只算同一台机器的在绑码——缺字段会
                // 回落 legacy，把同 device_id 其他机器也算进来（确认弹窗与融合判定错位）。
                val body = bodyWithIdentity(
                    context,
                    mapOf(
                        "code" to code.trim().uppercase().replace(" ", ""),
                        "device_id" to deviceId(context),
                    ),
                )
                val conn = URL(ActivationSdk.apiBase.trimEnd('/') + "/api/code-overlap").openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
                conn.setRequestProperty("X-Product", ActivationSdk.productId)   // X-Product 通道（批次2，v1.2）
                // 安装实例签名（同机判定实体化 §8.2；异常=不带头永不拒，§8.4）
                for ((k, v) in InstallationSigner.signForBody(context, body, "POST", "/api/code-overlap")) {
                    conn.setRequestProperty(k, v)
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val http = conn.responseCode
                val respBody = (if (http in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (http != 200) null else parseOverlapKeys(respBody)
            }.getOrElse { e ->
                Log.w(TAG, "code overlap failed: ${e.message}")
                null
            }
        }

    /** code-overlap 响应解析（纯函数，单测锚）：200 体 → overlap 源键列表；缺字段/坏
     *  JSON → null（与 HTTP 失败同路回退）；空数组合法（=纯跨源/无在绑） */
    internal fun parseOverlapKeys(body: String): List<String>? = runCatching {
        val arr = JSONObject(body).getJSONArray("overlap")
        List(arr.length()) { i -> arr.getString(i) }
    }.getOrNull()

    /**
     * 到期处置（M3；决策 #6 per-app 化；SDK 化改造）：逐个受管 app 检查——权益
     * 缺失/过期则回调宿主处置钩子（净屏=停其 uid 的过滤，意图关闭规则保留，续费后
     * 重开即恢复）。不再全局一刀切（per-app 到期互不牵连）。钩子未注册=不做任何
     * 处置（宿主只消费 State 自行判定亦合法）。
     */
    suspend fun enforceExpiry(context: Context) {
        val hook = ActivationSdk.onAppNotEntitled ?: return
        for (m in ActivationSdk.managedAppsProvider()) {
            val uid = runCatching {
                context.packageManager.getPackageUid(m.targetPackage, 0)
            }.getOrNull() ?: continue
            if (isEntitled(context, m.app)) continue
            hook(context, m)
            Log.w(TAG, "entitlement expired for ${m.app} (uid=$uid), host notified")
        }
    }

    /**
     * App 活跃上报（看板「累计安装设备/安装设备明细」，2026-09-21 三角色审查拍板）：
     * 每次回前台 fire-and-forget 上报 device_id 的盐化单次哈希，后端 /app/install
     * upsert 刷 last_seen（管理台「最近活跃」=打开/回前台即刷；未激活设备的活跃
     * 时间不再静止在首启）。上报 device_id = stableDeviceId(context)（重装稳定的
     * 设备 hash：Android ID 盐化哈希）；后端按 device_id 去重 upsert——首见行记
     * first_seen（首装/累计口径不变），已见行只刷 last_seen/app_ver，重装/升级
     * 不重复计数。原「版本变化才上报一次」（install_reported_ver 节流）已随本拍板
     * 移除（含 pref 读写），app_ver 仍跟随最新版本。与 GA4 first_open/session_start
     * 分事件不同，本项目合并单管道（first_seen 承接首装、last_seen 承接活跃），
     * 效果等价、本产品自定简化（upsert 无计数副作用）。
     * 隐私：device_id 为不可逆盐化哈希，不暴露原始设备标识。
     */
    suspend fun reportInstall(context: Context) {
        if (!ActivationSdk.installReportEnabled) return   // v1.1 上收配套开关（可配置，净屏沿用开启）
        val ver = ActivationSdk.xClientVersion
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject(
                    mapOf(
                        "device_id" to stableDeviceId(context).ifEmpty { deviceId(context) },
                        "app_pkg" to context.packageName,
                        "app_ver" to ver,
                    ) + deviceIdentityMap(context)   // 三元组（2026-11-24）：安装/活跃按机器归因
                )
                postInstallBody(context, body, ver)
            }.onFailure { Log.w(TAG, "install report error", it) }
        }
    }

    /** /app/install POST 管道单源（2026-11-18 拆分批抽出）：reportInstall（挂起，
     *  前台心跳）与 reportVerifyFailDiag（非挂起，激活链路内联上报）共用，防双份
     *  header/body 漂移。调用方自带 runCatching（诊断通道失败静默不冒泡）。
     *  diag 载荷仅 reportVerifyFailDiag 组装（三席审查 S3：不走 reportInstall 死参数）。 */
    private fun postInstallBody(context: Context, body: JSONObject, ver: String) {
        val conn = URL(ActivationSdk.apiBase.trimEnd('/') + "/app/install").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("X-Client-Version", ver)
        conn.setRequestProperty("X-Product", ActivationSdk.productId)   // X-Product 通道（批次2，v1.2）
        // 安装实例签名（同机判定实体化 §8.2；异常=不带头永不拒，§8.4）——三元组
        // 同源 body（deviceIdentityMap 拼入），X-Client-Version 走调用方 ver 参数
        for ((k, v) in InstallationSigner.signForBody(context, body, "POST", "/app/install")) {
            conn.setRequestProperty(k, v)
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) Log.w(TAG, "install report failed: $code")
    }

    /** 验签失败诊断上报（2026-11-18 拆分批）：随 /app/install 附 diag 字段，服务端
     *  落 op_log(kind=verify-fail) 供管理侧按设备定位劫持/篡改面。每设备每日 1 条
     *  限频（day 粒度先记后发，失败也计入窗口——防风暴重试，同 trial 节流口径）；
     *  上报失败静默，诊断通道不得影响激活主链路。非挂起：激活链路（IO 线程）内联
     *  调用，与挂起的 reportInstall 共用 postInstallBody 管道。 */
    private fun reportVerifyFailDiag(context: Context, diag: JSONObject?) {
        if (diag == null || !ActivationSdk.installReportEnabled) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = System.currentTimeMillis() / 86_400_000L
        if (prefs.getLong(K_DIAG_LAST_DAY, -1L) == today) return
        prefs.edit().putLong(K_DIAG_LAST_DAY, today).apply()
        runCatching {
            postInstallBody(
                context,
                JSONObject(
                    mapOf(
                        "device_id" to stableDeviceId(context).ifEmpty { deviceId(context) },
                        "app_pkg" to context.packageName,
                        "app_ver" to ActivationSdk.xClientVersion,
                        "diag" to diag,
                    ) + deviceIdentityMap(context)   // 三元组同源（审查 I-C 2026-11-26）：与 reportInstall 同形状，diag 通道带安装证明（服务端 upsert 容忍多余键）
                ),
                ActivationSdk.xClientVersion,
            )
        }.onFailure { Log.w(TAG, "verify-fail diag report failed", it) }
    }

    private fun sha256Hex(input: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    // ---------- 内部 ----------

    private fun postAuth(context: Context, path: String, body: JSONObject): AuthResult =
        runCatching {
            val primary = postAuthOnce(context, ActivationSdk.apiBase, path, body)
            // is 收窄在前（与 isLocalVerifyFail 首子句同款判断，行为等价）：primary 声明
            // 为宽 AuthResult，不收窄传不进 verifyFailRecovery(Failure)——上批 742104f
            // 编译遗留（Kotlin 未编译验证），解绑自然月批补修
            if (primary is AuthResult.Failure && isLocalVerifyFail(primary)) {
                verifyFailRecovery(context, primary, path, body)
            } else primary
        }.getOrElse {
            // 真机实证（2026-08-22）：服务端 200 但客户端仍报网络异常且 message 为空——
            // runCatching 吞栈无日志，logcat 空白无法定位；此处落日志保留完整栈
            Log.e(TAG, "postAuth failed: $path", it)
            AuthResult.Failure("网络异常，请稍后再试（${it.message ?: ""}）")
        }

    /** 激活族 200 响应本地校验失败判定（2026-11-18 三席审查 I-PM 拍板：验签与解析
     *  两分支同属「响应疑似被链路篡改/劫持」——域名劫持常见形态含结构损坏（HTML
     *  插页/截断体），一并纳入备域重放+诊断触发面）。 */
    private fun isLocalVerifyFail(r: AuthResult): Boolean =
        r is AuthResult.Failure && (r.errCode == ERR_SIG_VERIFY || r.errCode == ERR_RESP_PARSE)

    /** 激活族本地校验失败公共编排（2026-11-18 三席审查 I-1/I-3/I-2 合并修复）：
     *  先备域重放救主链路（诊断不插中间，消 90s 串行阻塞——对标 Sentry 异步
     *  transport），后限频上报合并诊断（fb_hit=备域是否也失败；解析分支 diag=null
     *  时上报精简形态）——主备双失败信号不再被日限频吞掉（原实现第二次上报不可达），
     *  base 恒标主域名失真随之消解（primary 实际来自主域，base 语义归正）。
     *  备域重放安全性=activate 同机幂等/redeem 已用码拒（I-4 见核验分支）/trial
     *  双锚幂等，均已实证。primary=主域结果（isLocalVerifyFail 必真）。
     *  postAuth 与 claimTrialImpl（三席审查 I-2 接线：trial 为新装设备首发撞墙点）
     *  两处共用，防编排漂移。 */
    private fun verifyFailRecovery(context: Context, primary: AuthResult.Failure, path: String, body: JSONObject): AuthResult {
        val fb = ActivationSdk.fallbackApiBase.trim()
        val retried = if (fb.isNotEmpty() && fb.trimEnd('/') != ActivationSdk.apiBase.trimEnd('/')) {
            Log.w(TAG, "local verify failed on primary ($path), retry once via fallback base")
            postAuthOnce(context, fb, path, body)
        } else null
        val fbFailed = retried != null && isLocalVerifyFail(retried)
        val mergedDiag = primary.diag?.put("fb_hit", fbFailed)
            ?: JSONObject(mapOf("base" to ActivationSdk.apiBase.trimEnd('/'), "fb_hit" to fbFailed))
        reportVerifyFailDiag(context, mergedDiag)
        if (retried == null) return primary
        // I-4：redeem 首请求可能已被服务端成功处理（码已置 used、权益已叠加），备域
        // 重放必得 invalid_code——binding-check 只读核验，权益已实际生效则按成功呈现
        // （对标 Stripe 幂等重试=返回原始成功响应语义；本产品无幂等键的自定简化补偿）。
        // 核验直连主域单跳（postAuthOnce 不递归编排），核验本身再失败则维持重放错误
        if (path == "/redeem" && retried is AuthResult.Failure && retried.errCode == "invalid_code") {
            val key = body.optString("key")
            if (key.isNotEmpty()) {
                val check = postAuthOnce(
                    context, ActivationSdk.apiBase, "/api/binding-check",
                    // 三元组字段（2026-11-24）：与 checkKeyOnce 同 body 口径（缺一会回落
                    // legacy，核验面与主巡检面口径分叉）
                    bodyWithIdentity(context, mapOf("key" to key, "device_id" to deviceId(context))),
                )
                if (check is AuthResult.Success) {
                    Log.i(TAG, "redeem fallback invalid_code but entitlement active via binding-check")
                    return check
                }
            }
        }
        return retried
    }

    /** 单域名一次激活族请求（2026-11-18 拆分批从 postAuth 抽出：主/备域名共用管道，
     *  备用域名重放复用同一段 HTTP 与错误映射，防双份 canonical 漂移）。
     *  网络异常原样上抛，由 postAuth 外层统一转「网络异常」文案。 */
    private fun postAuthOnce(context: Context, base: String, path: String, body: JSONObject): AuthResult {
        val conn = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        // doOutput 必须先开（真机实证修复：不开则 getOutputStream 直接抛 IOException，
        // 请求未发出即被 runCatching 转成「网络异常」——GET 链路无 body 故不受影响，
        // 激活/续费 POST 全挂在写 body 一步；M3 起缺失，激活链路首次真机全链路跑暴露）
        conn.doOutput = true
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("X-Client-Version", ActivationSdk.xClientVersion)
        conn.setRequestProperty("X-Product", ActivationSdk.productId)   // X-Product 通道（批次2，v1.2）
        // 安装实例签名（同机判定实体化 §8.2）：三元组同源自 body（bodyWithIdentity
        // 产物恒含三键）；密钥库异常=空 map 不带头（§8.4：服务端按无证明回落实体
        // 规则+留痕 inst-proof-fail，永不拒请求）。签名覆盖的字节=下方写出的同一
        // toString 字节（JSONObject.toString 确定性）。
        for ((k, v) in InstallationSigner.signForBody(context, body, "POST", path)) {
            conn.setRequestProperty(k, v)
        }
        // disconnect 入 try/finally（三席审查 S4：读响应抛 IOException 时也要归还
        // 连接池 socket；原 postAuth 同病随抽单源一并收口）
        val code: Int
        val respBody: String
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            code = conn.responseCode
            respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
        } finally {
            conn.disconnect()
        }
        if (code != 200) {
            val jo = runCatching { JSONObject(respBody) }.getOrNull()
            val errCode = jo?.optString("error")?.takeIf { it.isNotEmpty() }
            return AuthResult.Failure(
                mapError(code, respBody), errCode, parseDevices(jo),
                jo?.optBoolean("released", false) ?: false,
            )
        }
        return parseActivationResp(JSONObject(respBody))
    }

    /**
     * activationResp 同构响应解析（/activate、/api/binding-check(ok)、/api/trial-claim
     * 新发三端口共用——claim 即激活 2026-10-14，客户端单源防双份 canonical 漂移）：
     * 验签 receipt（公钥配置时）→ Entitlement。root 需含 key_id/tier[/receipt]。
     */
    private fun parseActivationResp(root: JSONObject): AuthResult = runCatching {
        val rc = root.getJSONObject("receipt")
        val pub = ActivationSdk.servicePubkeyHex
        if (pub.isNotEmpty()) {
            // 验签：v1/v2 两套 canonical（决策 #8）。v2 = kid|did|ver|apps排序|exps
            // 按 app 名排序("app:ts"逗号join)|tier|exp|iat；v1 保持老格式。
            val ver = rc.optInt("ver", 0)
            val canonical = if (ver >= 2) {
                val apps = (0 until rc.getJSONArray("apps").length())
                    .map { rc.getJSONArray("apps").getString(it) }.sorted()
                val exps = rc.getJSONObject("exps")
                val expsCanonical = exps.keys().asSequence().sorted()
                    .joinToString(",") { k -> "$k:${exps.getLong(k)}" }
                listOf(
                    rc.getString("kid"), rc.getString("did"), ver.toString(),
                    apps.joinToString(","), expsCanonical,
                    rc.getString("tier"), rc.getLong("exp").toString(), rc.getLong("iat").toString()
                ).joinToString("|")
            } else {
                // v1 canonical（审查 I2）：JSONArray.join(",") 会给元素加双引号
                // （"fanqie","hongguo"），与服务端 strings.Join 的 fanqie,hongguo 不符，
                // 配公钥后 v1 路径验签必失败——改 map+joinToString 拼裸值。
                val appsV1 = (0 until rc.getJSONArray("apps").length())
                    .map { rc.getJSONArray("apps").getString(it) }
                listOf(
                    rc.getString("kid"), rc.getString("did"),
                    appsV1.joinToString(","),
                    rc.getString("tier"), rc.getLong("exp").toString(), rc.getLong("iat").toString()
                ).joinToString("|")
            }
            val ok = Ed25519Verify.verify(
                hexToBytes(pub), canonical.toByteArray(Charsets.UTF_8),
                Base64.decode(rc.getString("sig"), Base64.DEFAULT)
            )
            if (!ok) {
                return@runCatching AuthResult.Failure(
                    MSG_SIG_VERIFY, ERR_SIG_VERIFY,
                    // 诊断载荷（2026-11-18 排查批，构造单源 buildVerifyFailDiag 可单测）
                    diag = buildVerifyFailDiag(pub, canonical, rc, root.optString("key_id"), ActivationSdk.apiBase.trimEnd('/')),
                )
            }
        }
        AuthResult.Success(
            Entitlement(
                keyId = root.getString("key_id"),
                expiries = parseExpiries(root),
                tier = root.getString("tier"),
                deviceLimit = root.optInt("device_limit", 1),
                kind = root.optString("entitlement_kind", ""),
            ),
            devices = parseDevices(root),
            fusedKeys = parseFusedKeys(root),
            // relay 能力位（v2.4 批3；shiyin-pricing-model.md §五.2 SDK 配套）：relay
            // 产品激活/binding-check/restore 恒携带（服务端 activationResp 下发），
            // persist 落 K_RELAY_MODE 驱动 prune 条件化。旧服务端无此键=false=legacy
            // 行为不变（宽松读同 fused_keys/entitlement_kind 先例）
            relay = root.optBoolean("relay", false)
        )
    }.getOrElse {
        Log.e(TAG, "parseActivationResp failed", it)
        AuthResult.Failure(MSG_RESP_PARSE, ERR_RESP_PARSE)
    }

    /** 被融合码清单解析（2026-11-04）：顶层 fused_keys 数组宽松读（旧平台无此键=空表，
     *  与 entitlement_kind 同型先例）；仅 activate 路径携带，binding-check/claim 不带 */
    private fun parseFusedKeys(root: JSONObject): List<String> {
        val arr = root.optJSONArray("fused_keys") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotEmpty() } }
    }

    // internal（模块内）：fused_keys 解析单测入口（2026-11-04 激活域收敛批次）
    internal fun parseFusedKeysForTest(json: String): List<String> = parseFusedKeys(JSONObject(json))

    // internal（模块内）：activationResp 解析单测入口（2026-11-18 拆分批——验签/
    // 解析两分支的文案+errCode+diag 断言面）
    internal fun parseActivationRespForTest(json: String): AuthResult = parseActivationResp(JSONObject(json))

    private fun mapError(code: Int, body: String): String {
        val err = runCatching { JSONObject(body).optString("error") }.getOrDefault("")
        return when (err) {
            "invalid_key" -> "激活码无效，请核对后重试"
            "revoked" -> "该激活码已被吊销，请联系售后"
            "expired" -> "该激活码已过期"
            // 「已是永久」（2026-11-13 报障修复）：设备已持有声明应用永久段（先永久
            // 后同 app 限时段激活），零增量被拒——非码过期，卡未消耗仍可转赠他人
            "already_permanent" -> "该设备此项权益已是永久，此卡无需激活"
            // binding-check(404)：本机未绑定该码（已解绑或从未绑定）；文案不含
            // 「已过期/已吊销/无效」，老版本 App 静默重放命中时不会误清本地码
            "not_bound" -> "该激活码未绑定本机（可能是已被新激活码顶替，或在其他设备解绑），无需重复解绑"
            "device_bound_other" -> "该激活码已在其他手机使用，绑定后才可用（如非本人操作请联系客服）"
            // 设备身份三元组（2026-11-24；2026-11-26 随解绑三元组闸+远程解绑退役修订，
            // 用户实机验证发现旧文案引导「设备管理解绑旧记录」已成死路）：
            // 同码在该 device_id 上已锚定另一套机型/DRM（刷机、换机、克隆都落这里）。
            // 自助出口已撤（解绑闸行有锚强制同机+面板实体过滤=他机占用行不可见不可解，
            // 「设备管理解绑旧记录」老流程废止）——所有 mismatch 场景统一走客服；
            // 原机锚轮换（刷机/隐私 ROM）同样需客服，Keystore 化后重评自助路径。
            "device_mismatch" -> "本机硬件信息与该码的绑定记录不一致，无法自助激活；如需换绑设备请联系客服协助"
            "device_limit" -> "设备数已满：请在原设备解绑，或到订单页查看换绑说明"
            "trial_used" -> "体验卡每设备限用 1 张，如需继续使用请购买月卡/年卡"
            // 试用域四码（2026-11-17 审计批2+三席 I-1 勘正；trial_device_mismatch
            // 2026-11-24 增 2026-11-25 批 3 随三端死面撤除）：仅 /api/trial-claim 下发，且 claim 链路在
            // claimTrialImpl 内自行分派、不走 mapError——本组映射是「未来文案出口预留
            // 契约面」，当前不可达（与 trial_ip_limit/trial_cap_reached 同型；勿误以为
            // 已接 UI）。
            "trial_ip_limit" -> "今天申请试用的设备较多，请明天再试"
            "trial_device_limit" -> "本机今日试用申请次数已达上限，请明天再试"
            "trial_disabled" -> "试用资格申请暂未开放，请稍后再试"
            "trial_cap_reached" -> "今日试用名额已发放完毕，请明天再试"
            // trial_test_build（2026-11-26 深夜拍板「test 版禁领试用」）：测试线构建
            // （版本名含 -testN）拒领商业试用——/test/ 测试包曾被外部枚举获取并被
            // 用于领取试用（11-25 批量领码 + 11-26 test29 设备）。预留文案契约面
            // （claim 链路 claimTrialImpl 内静默退避、当前不走 mapError——同上四码）
            "trial_test_build" -> "测试版不可领取试用，请下载正式版后重试"
            // trial_fake_version / trial_proof_required（2026-11-29 薅取实证两闸：
            // 假版本上界 trial_ver_ceiling + full 形状 proof 无效拒发——真客户端
            // 不可达（假版本=魔改、proof 无效=签名伪造/Keystore 异常），预留文案
            // 契约面；claim 链路 claimTrialImpl 内静默退避、当前不走 mapError——
            // 同 trial_test_build 五码惯例）
            "trial_fake_version" -> "试用资格校验未通过，请升级到最新版本后重试"
            "trial_proof_required" -> "试用资格校验未通过，请升级到最新版本后重试"
            "trial_blocked" -> "当前设备无法申请试用，请联系客服"
            // trial_device_mismatch 映射已删（2026-11-25 批 3 三端死面撤除：平台零产生点）
            "invalid_code" -> "充值码无效或已使用"
            "key_not_found" -> "请先用激活码（JP- 开头）开通后，再用充值码续费"
            "rate_limited" -> "操作过于频繁，请稍后再试"
            ERR_UPGRADE_REQUIRED -> "App 版本过旧，请到官网下载新版"
            else -> "服务异常（$code），请稍后再试"
        }
    }

    /** 验签失败诊断载荷构造（2026-11-18 拆分批；纯 JVM 可单测——公钥指纹/canonical
     *  哈希各取前 8 位（只判「同一设备同一形态失败」不泄露密钥材料）；skew=服务端
     *  签发时刻与本地钟差（秒，正=本地慢）——时钟回拨也会验签失败（iat 进 canonical），
     *  该字段直接分辨这类误报；key 取响应 key_id（激活族请求可回查订单）；
     *  base=本次请求主域名（区分主/备域名命中面）。 */
    internal fun buildVerifyFailDiag(
        pubHex: String, canonical: String, rc: JSONObject, keyId: String, base: String,
    ): JSONObject = JSONObject(
        mapOf(
            "pk_fp" to pubHex.take(8),
            "canon_hash" to sha256Hex(canonical).take(8),
            "skew" to (rc.getLong("iat") - System.currentTimeMillis() / 1000),
            "did" to rc.optString("did"),
            "key" to keyId,
            "base" to base,
        )
    )

    /** receipt JSON 组装 seam（组1 块4 测试面）：persist 落盘形状单源，纯 JVM
     *  可与 parseReceipt 往返断言（不丢字段/口径不漂）。 */
    internal fun buildReceiptJson(e: Entitlement, deviceId: String, iatSec: Long, nowMs: Long): String {
        val exps = JSONObject()
        e.expiries.forEach { (app, ts) -> exps.put(app, ts) }
        val receipt = JSONObject()
        receipt.put("kid", e.keyId)
        receipt.put("did", deviceId)
        receipt.put("ver", 2)
        receipt.put("apps", e.apps.sorted().joinToString(","))
        receipt.put("exps", exps)
        receipt.put("tier", e.tier)
        // kind 随 receipt 落盘（组1 块4：离线态判定不依赖网络；旧持久化无此键→
        // parseReceipt 回落空串→isTrial() 过渡比对，见 Entitlement.kind 注释）
        receipt.put("kind", e.kind)
        // 聚合 exp（v1 兼容口径：min 非零，全 0 则 0）；per-app 以 exps 为准
        receipt.put("exp", e.expiries.values.filter { it != 0L }.minOrNull() ?: 0L)
        receipt.put("iat", iatSec)
        receipt.put("device_limit", e.deviceLimit)
        return receipt.toString()
    }

    private fun persist(context: Context, key: String, r: AuthResult.Success) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // D-07 锚刷新：服务端确认成功（激活族/binding-check 落库统一入口）
        touchServerConfirm(p, effectiveNowSeconds(p))
        val e = r.e
        val receipt = buildReceiptJson(e, deviceId(context), System.currentTimeMillis() / 1000, System.currentTimeMillis())

        // macLock（2026-11-23）：读 receipts 进锁——原读在锁外，与 clearKey/自动激活
        // 并发时整段回写会覆盖丢码
        synchronized(macLock) {
            val rcpts = receiptsMap(p).toMutableMap()
            rcpts[key] = receipt

            // 选主归一（B4-4 尾巴拍板 2026-11-26「相加+统一 pickPrimary」）：primary
            // 恒等 pickPrimary 全量重算——原「最近激活覆写」与码卡主行规则分叉
            // （31 证据「选主 3 处互不相同」；D2-A03 漂移：巡检共享本入口，巡检顺序
            // 曾决定主码）。本函数=激活/巡检/绑定检查统一入口，一处收口全链对齐。
            val primaryNow = recomputePrimary(rcpts, effectiveNowSeconds(p))

            p.edit()
                .putString(K_RECEIPTS, JSONObject(rcpts).toString())
                .putString(K_PRIMARY, primaryNow)
                .putLong(K_LAST_SEEN, System.currentTimeMillis())
                .apply()
            // relay 能力位（v2.4 批3）：与凭证同事务落——任一激活/巡检通道携带即置位，
            // legacy 响应不回退（能力位单调，防 legacy 巡检误降级 relay 态；全清走 clear()）
            if (r.relay) p.edit().putBoolean(K_RELAY_MODE, true).apply()
            // 注意：persist 不清绑定态标记——/redeem 续期路径也复用本函数而服务端
            // RedeemCode 不触碰 devices 行，「清标记=恢复绑定」语义归调用方表达
            // （refreshOnStart ok / activateOrRedeem JP- 成功两处显式清理）
            writeStateMac(p)
        }
        invalidateStateCache()
    }

    /**
     * 解析本地 receipt：新格式（含 exps map，per-app）优先；旧格式（无 exps，
     * apps + exp 单值）本地展开为 {app: exp 各 app 同值}——离线老用户自愈
     * （决策 #6）。deviceLimit 从 device_limit 字段读（修复写死 1 的问题）。
     */
    private fun parseReceipt(json: String): Entitlement? = runCatching {
        val o = JSONObject(json)
        val expiries: Map<String, Long> = if (o.has("exps")) {
            val ex = o.getJSONObject("exps")
            ex.keys().asSequence().associateWith { ex.getLong(it) }
        } else {
            val apps = o.getString("apps").split(",").filter { it.isNotEmpty() }
            val exp = o.getLong("exp")
            apps.associateWith { exp }
        }
        Entitlement(
            keyId = o.getString("kid"),
            expiries = expiries,
            tier = o.getString("tier"),
            deviceLimit = o.optInt("device_limit", 1),
            kind = o.optString("kind", ""),
        )
    }.getOrNull()

    // internal（模块内）：⑤persist→parse 往返单测入口（组1 块4）
    internal fun parseReceiptForTest(json: String): Entitlement? = parseReceipt(json)

    /** 服务端响应 expiries 解析：v2 有 per-app map；v1 无 map 时 apps+expires_at 展开为同值 */
    private fun parseExpiries(root: JSONObject): Map<String, Long> {
        if (root.has("expiries")) {
            val o = root.getJSONObject("expiries")
            return o.keys().asSequence().associateWith { o.getLong(it) }
        }
        val apps = (0 until root.getJSONArray("apps").length())
            .map { root.getJSONArray("apps").getString(it) }
        val exp = root.getLong("expires_at")
        return apps.associateWith { exp }
    }

    /** 服务端 devices 列表解析（设备管理面板；成功响应与 device_bound_other 409 均携带，
     *  每行已带 self 标记） */
    private fun parseDevices(root: JSONObject?): List<BoundDevice> {
        val arr = root?.optJSONArray("devices") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            BoundDevice(
                deviceId = o.optString("device_id"),
                deviceName = o.optString("device_name"),
                boundAt = o.optLong("bound_at", 0),
                isSelf = o.optBoolean("self", false),
            )
        }
    }

    /** 单调推进 last_seen（仅前进不后退）并重写 MAC；60s 节流（I9：高频 current()
     *  不再每次触发 Keystore 重算+写盘，防回拨语义不变——effectiveNow 取存的值）。
     *  macLock：payload 写入与 MAC 校验互斥（竞态修复 2026-10-14，见字段注释） */
    private fun touchLastSeen(p: android.content.SharedPreferences) {
        synchronized(macLock) {
            val now = System.currentTimeMillis()
            val last = p.getLong(K_LAST_SEEN, 0L)
            if (now <= last) return
            if (now - lastSeenWriteAt < LAST_SEEN_THROTTLE_MS && last > 0L) return
            p.edit().putLong(K_LAST_SEEN, now).apply()
            writeStateMac(p)
            lastSeenWriteAt = now
        }
    }

    /** 回拨判定：系统时间显著落后 last_seen 时，以 last_seen 为准（容忍 5 分钟） */
    private fun effectiveNowSeconds(p: android.content.SharedPreferences): Long {
        val now = System.currentTimeMillis()
        val last = p.getLong(K_LAST_SEEN, 0L)
        val eff = if (now + ROLLBACK_TOLERANCE_MS < last) last else now
        return eff / 1000
    }

    /**
     * 服务端确认锚刷新（D-07，max 单调防回拨）：binding-check/激活族任何结构化
     * 服务端应答（AuthResult.Success 或 errCode 非空 = 有真实响应）即调用；
     * 网络异常/no-answer 不刷（宽限窗口从最近确认起算）。
     */
    private fun touchServerConfirm(p: android.content.SharedPreferences, nowSec: Long) {
        val cur = p.getLong(K_LAST_SERVER_CONFIRM, 0L)
        if (nowSec > cur) p.edit().putLong(K_LAST_SERVER_CONFIRM, nowSec).apply()
    }

    /**
     * grace 感知的判定时钟（D-07，并入 effectiveNowSeconds seam——全部权益读面
     * 换用本函数）：offlineGraceDays>0 且距最近服务端确认超窗 → 返回 GRACE_EXPIRED_NOW
     * （超窗语义=「断网超窗即全部失效」——审查 I-2：永久权益（exp=0）在 MAX 时钟
     * 下同样判失效（validAt 单点排除），防断网逃逸撤权；35 拍板「撤权最大离线
     * 窗口 30 天」）。graceDays=0（缺省）或从未有过服务端确认（全新安装未联网）
     * → 原样返回（不限）。
     *
     * 审查 C-1 勘误（2026-11-25 批 3）：首行曾误写为调自身（批量替换 seam 时误伤
     * 定义体）——无限自递归 StackOverflow，权益读面全链必崩；正身=调
     * effectiveNowSeconds。
     */
    private fun graceAwareNow(p: android.content.SharedPreferences): Long {
        val now = effectiveNowSeconds(p)
        val days = ActivationSdk.entitlementConfig.offlineGraceDays
        if (days <= 0) return now
        val confirmedAt = serverConfirmAt(p)
        if (confirmedAt <= 0L) return now // 从未联网确认：无锚不限（首启离线不误杀）
        return if (now - confirmedAt > days * 86400L) GRACE_EXPIRED_NOW else now
    }

    /**
     * 服务端确认时刻（审查 I-4，2026-11-25 批 3）：优先取 K_LAST_SERVER_CONFIRM；
     * 无锚键时回落各 receipt.iat 最大值（receipts 受 Keystore MAC 保护——root/ADB
     * 删锚键无法重置窗口；升级用户首次读时落锚，冷路径一次性）。
     */
    private fun serverConfirmAt(p: android.content.SharedPreferences): Long {
        val direct = p.getLong(K_LAST_SERVER_CONFIRM, 0L)
        if (direct > 0L) return direct
        var mx = 0L
        for ((_, receiptJson) in receiptsMap(p)) {
            val iat = runCatching { JSONObject(receiptJson).optLong("iat", 0L) }.getOrDefault(0L)
            if (iat > mx) mx = iat
        }
        if (mx > 0L) p.edit().putLong(K_LAST_SERVER_CONFIRM, mx).apply()
        return mx
    }

    // ---------- Keystore MAC 完整性 ----------

    private fun mac(p: android.content.SharedPreferences): String? = runCatching {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(KEYSTORE_ALIAS)) {
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
            kg.init(
                KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256).build()
            )
            kg.generateKey()
        }
        val mac = Mac.getInstance("HmacSHA256").apply { init(ks.getKey(KEYSTORE_ALIAS, null)) }
        // 多码 MAC payload：keys 映射 + 全部 receipt（排序拼接，确定性）+ last_seen
        val rcpts = receiptsMap(p).toSortedMap()
        val keysStr = rcpts.entries.joinToString(";") { (k, v) -> "$k=${v.hashCode()}" }
        val legacy = p.getString(K_RECEIPT, "").orEmpty()
        val payload = keysStr + "|" + legacy + "|" + p.getLong(K_LAST_SEEN, 0L)
        android.util.Base64.encodeToString(mac.doFinal(payload.toByteArray()), android.util.Base64.NO_WRAP)
    }.getOrNull()

    // MAC 完整性读写锁（2026-10-14 竞态修复）：payload 成分（receipts/last_seen）的
    // 写入与 MAC 计算/校验必须互斥——否则 verify 读 stored 与现算 fresh 的间隙里另一
    // 线程 touchLastSeen/persist 改 payload → 误判 mismatch → clear() 清掉刚落库的
    // 凭证（实测：CLAIMED 事件 27ms 内主线程并发 current() 即现形，状态行闪回「开通」
    // 后靠退避重试自愈）。Kotlin synchronized 同对象可重入，嵌套调用安全
    private val macLock = Any()

    private fun writeStateMac(p: android.content.SharedPreferences) {
        synchronized(macLock) {
            mac(p)?.let { p.edit().putString(K_MAC, it).apply() }
        }
    }

    private fun verifyStateMac(p: android.content.SharedPreferences): Boolean {
        synchronized(macLock) {
            val stored = p.getString(K_MAC, null)
            if (stored == null) {
                // 无 MAC 分两种（2026-10-14 修复）：①全新安装/pm clear——SP 无任何凭证，
                // 放行（MAC 由 persist 重建；此前一律 false → computeCurrent 误判篡改走
                // clear()，把 claim 前置的 K_TRIAL_PENDING 等启动早期标志连带清掉，资格卡
                // 静默漏弹）；②有凭证而无 MAC——手改 SP 注入 receipt 的篡改信号，维持 fail。
                val hasPayload = p.getString(K_RECEIPTS, null) != null ||
                    p.getString(K_RECEIPT, null) != null || p.getString(K_APP_KEYS, null) != null
                return !hasPayload
            }
            val fresh = mac(p) ?: return true // Keystore 不可用时降级放行（少数 ROM）
            return stored == fresh
        }
    }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

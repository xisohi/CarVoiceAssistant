package com.xisohi.car.voiceassistant.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Handler
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.xisohi.car.voiceassistant.MainActivity
import com.xisohi.car.voiceassistant.R
import com.xisohi.car.voiceassistant.core.wakeword.WakeWordEngine  // 使用您指定的包
import com.xisohi.car.voiceassistant.download.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.media.ToneGenerator
import android.media.AudioManager
import com.xisohi.car.voiceassistant.core.monitor.AudioFocusManager
import com.xisohi.car.voiceassistant.core.monitor.NetworkMonitor
import com.xisohi.car.voiceassistant.core.monitor.PhoneStateMonitor

class VoiceAssistantService : Service() {

    enum class State { IDLE, LISTENING, PROCESSING, SPEAKING }


    /**
     * 音频帧数据类（生产者-消费者模式用）
     * 录音线程只负责读音频和封装成 AudioFrame 入队，识别线程负责所有处理
     * 注意：不用 data class，因为 data class 自动生成的 equals() 对 ShortArray 用引用比较，
     * 可能导致 queue.contains()/remove() 行为错误。这里只需要数据容器，用普通 class。
     */
    private class AudioFrame(
        val data: ShortArray,
        val length: Int
    )

    companion object {
        const val ACTION_START = "com.xisohi.car.voiceassistant.action.START"
        const val ACTION_STOP = "com.xisohi.car.voiceassistant.action.STOP"
        const val ACTION_WAKE_TRIGGER = "com.xisohi.car.voiceassistant.action.WAKE_TRIGGER"
        private const val CHANNEL_ID = "voice_assistant"
        private const val NOTIF_ID = 1
        private const val MAX_RECORD_MS = 20_000L  // 最长录音 20 秒（给用户足够时间说话）
        private const val MIN_RECORD_MS = 800L     // 最短录音 800ms（和静音判定一致）
        private const val WAIT_SPEECH_TIMEOUT_MS = 8_000L  // 用户开口前的等待上限（8秒没有效声音就自动退出，避免无限循环"没有听清"）
        private const val EXTERNAL_NAV_PAUSE_MS = 30_000L   // 拉起支持语音选择的导航后，暂停唤醒监听的时长（给导航让出麦克风）

        /**
         * 录音落盘开关（调试用）：
         * true  = 每次识别后把识别器收到的 PCM 存成 wav（AudioSaver，保留最近 10 条约 3MB），
         *         用于回听判断录音质量/环境噪音。
         * false = 不落盘，识别流程完全不受影响（识别用的是内存 PCM 流）。
         * 排查识别或拾音问题时改 true 重新编译即可，无需改其他代码。
         */
        private const val SAVE_RECORDINGS = false


        // ===== 自适应静音阈值参数 =====
        // 不再使用固定阈值，改为启动时采样环境噪音动态计算
        // 公式：adaptiveThreshold = ambientRms * NOISE_MULTIPLIER，并限制在 [MIN, MAX] 区间
        // 注意：车机环境通常很安静（环境噪音 RMS 50-150），下限不能设太高，
        // 否则正常说话的轻音（辅音、轻声）会被误判为静音，导致录音只录前半段。
        // ★ 2026-10-01 真车机实测：拾音弱/远场时正常语音原始 RMS 仅 24~140，
        // 旧下限 300 会把"识别器仍在出字"的语音帧全判成静音，累计 800ms 即切断录音（半截话）。
        // 下限降到 150：底噪（实测 23~115）×2 后 46~230，150 仍能区分底噪，同时放过正常轻音。
        private const val SILENCE_RMS_MIN = 150f      // 绝对下限（真车机拾音弱，150 放过轻音、仍隔底噪）
        private const val SILENCE_RMS_MAX = 1200f     // 绝对上限（防止噪音过大导致阈值过高）
        private const val NOISE_MULTIPLIER = 1.5f     // 环境噪音倍数（1.5：开口检测更敏感，应对车机播报/轻声场景）
        private const val NOISE_WARMUP_MS = 100L      // 丢弃前 100ms（录音启动爆音）
        private const val NOISE_SAMPLE_MS = 300L      // 环境噪音采样时长
        // ★ 2026-10-15 VAD修复④：识别文本稳定结束阈值（ms）——
        // 环境残留声（音乐/行驶噪声）原始 RMS 66~149 与静音阈值 150 临界抖动，静音计数永远凑不齐，
        // 只靠"静音累计"会拖到 20s 超时。识别器已出过字且这么久不再出新字 = 用户说完了，直接收尾。
        // 取 1500ms：比静音结束（1200ms）略长，正常长句停顿不会误切；比 20s 超时短得多。
        private const val PARTIAL_STABLE_END_MS = 2_000L

        @Volatile
        private var instance: VoiceAssistantService? = null

        /**
         * 取消外部导航暂停，立即恢复唤醒监听。
         * 用户点击悬浮球手动唤醒时调用（FloatViewService.triggerWake() 里调用）。
         * 如果TTS正在播报导航，会停止TTS让onSpeakDone()立即执行导航（不取消导航）。
         */
        fun cancelExternalNavPause() {
            instance?.cancelExternalNavPause()
        }

        @Volatile
        var currentState: State = State.IDLE
            private set

        @Volatile
        var lastRecognizedText: String = ""
            private set

        // 当前录音的 RMS 值（实时值，录音结束后停留在最后一帧）
        @Volatile
        var currentRms: Int = 0
            private set

        // ============================================================
        // 车机唤醒广播接收器（动态注册，不受 Android 8.0+ 静态广播限制）
        // 熄火点火时，蓝牙等系统应用会发送这些广播，我们收到后拉起 App
        // ============================================================
        private var carWakeupReceiver: android.content.BroadcastReceiver? = null

        // 需要监听的唤醒广播 Action 列表
        // 已通过系统日志验证：熄火时发送 DO_SHUTDOWN/ACC_OFF/DO_SLEEP，点火时发送 USER_PRESENT/DO_WAKEUP/DO_WAKEUP_DOFUN/ACC_ON
        // ★ 审计 #23 修复：允许通过 SharedPreferences("voice_assistant_prefs", "car_wakeup_actions", StringSet) 覆盖——
        // 不同车机厂商广播不同，被厂商定制替换时可写入自定义列表后重启服务；无自定义时用内置默认 7 个。
        private const val KEY_CAR_WAKEUP_ACTIONS = "car_wakeup_actions"
        private val DEFAULT_WAKEUP_ACTIONS = listOf(
            // 屏幕点亮（熄火点火时屏幕会亮）
            android.content.Intent.ACTION_SCREEN_ON,
            // 电源连接（ACC 点火时可能触发）
            android.content.Intent.ACTION_POWER_CONNECTED,
            // 用户解锁（点火时确认存在）
            android.content.Intent.ACTION_USER_PRESENT,
            // 云知声系广播（静态注册被系统阻止，动态注册可以收到）
            "com.unisound.intent.action.ACC_ON",          // 点火时确认存在
            "com.unisound.intent.action.DO_WAKEUP",        // 点火时确认存在
            "com.unisound.intent.action.DO_WAKEUP_DOFUN",  // 点火时确认存在（新增）
            "com.unisound.intent.action.Baios_WAKEUP"      // 360 用的唤醒广播，保留备用
        )
        // ★ 完善：改为每次读取（不用 lazy）——lazy 是进程级缓存，保存自定义列表后"重启服务"不会重新读取；
        // getter 每次访问读 SharedPreferences，服务重启（stop+start）后 onCreate 重新注册接收器即生效
        private val WAKEUP_ACTIONS: List<String> get() {
            val custom = instance?.getSharedPreferences("voice_assistant_prefs", MODE_PRIVATE)
                ?.getStringSet(KEY_CAR_WAKEUP_ACTIONS, null)
            return if (custom.isNullOrEmpty()) DEFAULT_WAKEUP_ACTIONS else custom.toList()
        }

        // 本次录音的 RMS 峰值（设置页显示这个值，车机上看不到日志，峰值更有意义）
        // 下次录音开始时重置为0
        @Volatile
        var peakRms: Int = 0
            private set

        @Volatile
        var lastPartialText: String = ""
            private set

        @Volatile
        var lastIntentResult: String = ""
            private set

        val isRunning: Boolean get() = instance != null

        fun start(context: Context) {
            val intent = Intent(context, VoiceAssistantService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            instance?.stopSelf()
        }

        /**
         * ★ 完善：重载意图规则（调试/OTA 热更新 intents.json 后调用，无需重启服务）。
         * @return true=重载成功；false=服务未运行或配置损坏（保持旧规则）
         */
        fun reloadIntentRules(): Boolean = instance?.reloadIntentRules() ?: false
    }

    /**
     * ★ 完善：重载意图规则（由 MainActivity 经 companion 转发调用；intentParser 在 onCreate 初始化）
     */
    fun reloadIntentRules(): Boolean = intentParser.reloadRules()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var wakeWordEngine: WakeWordEngine
    private lateinit var intentParser: IntentParser
    private var toneGenerator: ToneGenerator? = null

    // ---------- 百度流式识别相关（线程安全） ----------
    /**
     * 百度检测到说话结束的标志（asr.end 事件触发）
     * 必须用 AtomicBoolean，不能用普通局部变量！
     * 原因：百度回调线程写，IO 录音线程读，普通变量没有 happens-before 保证，
     * JIT 可能把变量缓存在寄存器里，导致录音循环永远看不到 true，直到 20 秒超时。
     */
    private val shouldStopRecording = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 百度 asr.end 触发的时间（用于继续喂 400ms 尾部音频）
     * asr.end 之后，百度还需要 ~200ms 才会吐 final_result，
     * 这期间应该继续喂音频，否则最后一个字的尾音可能丢失。
     */
    @Volatile
    private var speechEndedAt: Long = 0L
    /** 标记是否正在播放唤醒提示音（TTS 播报 tts_wake_prompt，当前"主人您请说"），用于 onSpeakDone 中区分 */
    private var isWakePromptSpeaking = false

    // ---------- 音量控制（已移到 AudioFocusManager） ----------
    private lateinit var audioFocusManager: AudioFocusManager
    // 没听懂后是否需要重新监听（true=TTS说完后直接开始录音，不需要唤醒词）
    private var isRetryListening = false
    // "网络不好，请再说一遍"提示播报中（true=TTS播完后直接启动离线识别，不需要唤醒词）
    // 用于在线识别失败/超时回退场景：用户第一遍语音已丢，提示后让用户重说
    private var isNetworkRetryPromptSpeaking = false

    // 待执行的导航意图（TTS播完后再拉起高德，避免TTS和高德语音同时响）
    private var pendingNavIntent: VoiceIntent? = null
    // 拉起支持语音选择的导航后，TTS播完触发暂停唤醒监听（给导航让出麦克风）
    @Volatile
    private var pendingExternalNavPause = false
    private var externalNavPauseRunnable: Runnable? = null  // 外部导航暂停的恢复定时器

    // 本次识别用户是否开口了（用于区分"没开口超时"和"开口了但没识别到内容"）
    private var hasSpeechStartedThisSession = false
    // 连续没说话的重试次数（唤醒后长时间不说话，连续2次就自动退出，避免无限循环"没有听清"）
    private var noSpeechRetryCount = 0
    private val MAX_NO_SPEECH_RETRY = 2  // 最多重试2次，第3次就自动退出
    // 标记本次识别是否是"在线识别失败后回退到离线"的场景
    // 用于防止无限循环：在线失败→回退离线→离线失败→又调用startRecognition()→又选在线→又失败...
    private var isFallbackFromOnline = false
    // 连续在线识别失败次数（用于网络不通或Key错误时自动降级为离线，避免每次都要等在线超时）
    private var consecutiveOnlineFailures = 0
    private val MAX_CONSECUTIVE_ONLINE_FAILURES = 3  // 连续失败3次后暂时降级为离线
    // ★ 在线降级的恢复点：原实现降级后"直到应用重启"才回到在线（只有"在线成功"会清零计数），
    // 网络恢复后用户也回不来。这里记录降级时刻，降级满 ONLINE_DOWNGRADE_RETRY_MS 就放行一次在线尝试。
    private var onlineDowngradeAt = 0L
    private val ONLINE_DOWNGRADE_RETRY_MS = 5 * 60_000L
    // ★ 在线识别超时6秒：实测无网环境下百度 SDK token 获取失败内部重试可达 14 秒，
    // 期间用户第一遍语音已被百度录走丢弃，回退离线时用户早已说完 → 离线识别必然为空。
    // 缩短到 6 秒：正常网络下流式识别 1-4 秒即出结果，6 秒足够；
    // 无网/弱网下应用层先于 SDK 失败回调触发回退，用户语音仍在录音窗口内，离线能接住。
    private val ONLINE_RECOGNITION_TIMEOUT_MS = 6_000L
    // 在线识别超时定时器（用于取消超时回调）
    private var onlineTimeoutRunnable: Runnable? = null
    private var recognitionSessionId = 0L  // 识别会话ID，防止旧协程误清新job
    // 标记在线识别是否已经收到结果（避免超时和回调同时触发）
    private var onlineResultReceived = false
    // ★ 离线识别是否正在运行（防止在线失败回调多次触发回退 → 两个 AudioRecord 并发录音，
    //   第二个 AudioRecord.start() 会失败 status=-38，且会抢麦克风导致识别无效）
    @Volatile
    private var offlineRecognitionActive = false
    // 网络监控器（网络状态监听、连通性检测、缓存管理）
    private lateinit var networkMonitor: NetworkMonitor

    // 电话状态监控：通话中暂停唤醒监听，通话结束后恢复
    private val phoneStateMonitor = PhoneStateMonitor(this, object : PhoneStateMonitor.Callback {
        override fun onCallStarted() {
            if (isWakeListening) {
                LogUtils.d("VoiceService", "电话中，暂停唤醒监听")
                stopWakeListening()
            }
        }
        override fun onCallEnded() {
            if (!isWakeListening) {
                LogUtils.d("VoiceService", "电话结束，恢复唤醒监听")
                startWakeListening()
            }
        }
    })
    // 网络变化防抖：5秒内的连续回调只处理一次（避免WiFi/4G切换时频繁清空缓存）
    private lateinit var skillExecutor: SkillExecutor
    private lateinit var ttsEngine: TtsEngine
    private lateinit var placeMatcher: PlaceMatcher  // 地名模糊匹配器（导航同音字纠正）
    private lateinit var baiduAsrManager: BaiduAsrManager  // 百度语音识别（在线，识别率更高）

    private var recognitionJob: Job? = null
    // ★ 当前活动的离线识别录音器（onDestroy 时用于主动 stop，中断阻塞中的 record.read()；
    //    协程 finally 里会置回 null）
    @Volatile
    private var activeRecord: android.media.AudioRecord? = null
    // ★ P1（审计 v6 追加）：活动识别器/降噪器引用——onDestroy 主线程直接 release，
    // 不再依赖协程 finally 释放（消除 runBlocking 主线程阻塞 ≤1.5s 的 ANR 风险）。
    // 协程 finally/catch 在非销毁路径（serviceDestroyed=false）释放并置回 null。
    @Volatile
    private var activeRecognizer: SpeechRecognizer? = null
    @Volatile
    private var activeNoiseReducer: AudioNoiseReducer? = null
    // ★ P1：服务销毁标志——置位后协程 finally/catch 跳过资源释放（由 onDestroy 统一释放），
    // 避免主线程 release 与协程 finally release 双释放。
    @Volatile
    private var serviceDestroyed = false
    // 小模型加载快（<1秒），不需要预加载，每次识别时直接创建即可

    // 唤醒音频采集线程
    // ★ @Volatile：主线程赋值（startWakeListening/stopWakeListening）与唤醒线程读取
    //   （resetWakeStateIfCurrent 的 === 比较、while(isWakeListening) 循环）跨线程，须保证可见性；
    //   搭配 startWakeListening 里"先赋值再 start"，唤醒线程任何时刻早退都能匹配到自身引用。
    @Volatile
    private var wakeAudioThread: WakeAudioThread? = null
    @Volatile
    private var isWakeListening = false

    // ★ 唤醒线程抢占麦克风失败后的自动重试间隔
    private val WAKE_START_RETRY_MS = 3_000L

    /**
     * 麦克风被占用导致唤醒线程启动失败时的延迟重试。
     * 场景：导航/音乐 App 正占着麦克风（我们并不知道，needsMicPause=false），
     * 或百度 SDK 尚未释放麦克风。只复位状态而不重试的话，虽然不会再"卡死"，
     * 但在用户下次交互之前仍然是聋的 —— 这里让它在麦克风空出后自动恢复。
     */
    private val wakeRestartRunnable = Runnable {
        if (serviceDestroyed || isWakeListening) return@Runnable
        if (currentState != State.IDLE || recognitionJob?.isActive == true) {
            // 正在播报/识别中，等这一轮走完后的 resumeWake() 自然启动监听即可
            LogUtils.d("WakeState", "跳过唤醒监听重试（state=$currentState, 识别中=${recognitionJob?.isActive == true}）")
            return@Runnable
        }
        LogUtils.i("WakeState", "麦克风已空出，重试启动唤醒监听")
        startWakeListening()
    }

    /**
     * 复位唤醒监听状态（仅当退出的就是"当前"那个线程时）。
     *
     * ★ 必须覆盖唤醒线程的**每一条**退出路径：`startRecording()` 重试三次仍失败
     * （麦克风被占）、`AudioRecord` 初始化失败等早退分支都在 `try/finally` **之外**，
     * 原先不复位状态 ⇒ isWakeListening 卡在 true，而 startWakeListening() 第一行就是
     * `if (isWakeListening) return`，于是唤醒词彻底失效 —— 代码注释里写着"startRecording()
     * 可能因为麦克风被占用而失败"说明作者知道会发生竞争，但只处理了重试、没处理重试也失败。
     * 侥幸能自愈的路径只有：点悬浮球手动唤醒、来一通电话、重启服务。
     */
    private fun resetWakeStateIfCurrent(thread: Thread) {
        if (wakeAudioThread === thread) {
            isWakeListening = false
            wakeAudioThread = null
        }
    }

    private fun scheduleWakeRestart() {
        mainHandler.removeCallbacks(wakeRestartRunnable)
        mainHandler.postDelayed(wakeRestartRunnable, WAKE_START_RETRY_MS)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // ★ 立即进入前台：startForegroundService 后 Android 8+ 要求 5 秒内 startForeground，
        //   否则 RemoteServiceException 杀进程。通知渠道 + 前台通知必须在任何耗时初始化之前完成
        //   （此前 startForeground 在 onStartCommand 才调用，KWS 模型主线程加载会吃穿 5 秒窗口）。
        createChannel()
        startForegroundCompat()

        // 初始化音频焦点管理器
        audioFocusManager = AudioFocusManager(this)
        // 初始化网络监控器
        networkMonitor = NetworkMonitor(this, scope)
        // 注册网络变化监听：开/关热点、进/出隧道时触发，清空网络缓存
        networkMonitor.start(object : NetworkMonitor.Callback {
            override fun onNetworkAvailable() {
                // 网络已连接，NetworkMonitor 内部会延迟1秒后异步检测
            }
            override fun onNetworkLost() {
                // 网络已断开，NetworkMonitor 内部会清空缓存
            }
        })

        // 注册电话状态监听：通话中暂停唤醒监听，避免麦克风冲突和误唤醒
        phoneStateMonitor.start()

        // 注册车机唤醒广播接收器（动态注册，熄火点火时通过蓝牙等广播拉起 App）
        registerCarWakeupReceiver()

        currentState = State.IDLE

        // 初始化官方 WakeWordEngine（★ 懒加载：构造只注册配置，首次唤醒 process() 时才加载
        // 5.4MB KWS 模型——服务 onCreate 不再被模型加载阻塞，startForeground 5 秒窗口安全）
        wakeWordEngine = WakeWordEngine(this)
        LogUtils.i("VoiceService", "唤醒引擎就绪（懒加载，首次唤醒时加载 KWS 模型）")
        // 读取保存的灵敏度配置（手动参数优先，否则用档位）
        val prefs = getSharedPreferences("voice_assistant_prefs", MODE_PRIVATE)
        val savedThreshold = prefs.getFloat("wake_threshold_override", -1f)
        val savedGain = prefs.getFloat("wake_gain_override", -1f)
        if (savedThreshold > 0 && savedGain > 0) {
            WakeWordEngine.setGainAndThreshold(savedGain, savedThreshold)
            LogUtils.i("VoiceService", "唤醒灵敏度: 自定义 (增益=$savedGain, 阈值=$savedThreshold)")
        } else {
            val savedSens = prefs.getInt("wake_sensitivity", 1)
            WakeWordEngine.setSensitivity(savedSens)
            LogUtils.i("VoiceService", "唤醒灵敏度: ${WakeWordEngine.getSensitivityName()} (增益=${WakeWordEngine.getAudioGain()}, 阈值=${WakeWordEngine.getDetectionThreshold()})")
        }

        // 读取保存的识别增益（asrGain），避免服务重启后用户设置丢失
        val savedAsrGain = prefs.getFloat("asr_gain_override", 8.0f)
        WakeWordEngine.setAsrGain(savedAsrGain)
        LogUtils.i("VoiceService", "识别增益: ${WakeWordEngine.getAsrGain()}")

        // ★ 2026-11-18：KWS 模型后台预热。此前模型在唤醒线程第一帧同步加载，
        //   录音线程被卡住 15s 左右，环形缓冲溢出、之后帧率持续错乱（实测 0.1s 音频耗 2.3s）。
        //   改为服务启动即后台加载，录音线程只丢帧不阻塞；预热完成前唤不醒属预期。
        Thread {
            val t0 = SystemClock.elapsedRealtime()
            val ok = wakeWordEngine.warmUp()
            val cost = SystemClock.elapsedRealtime() - t0
            LogUtils.i("VoiceService", "KWS 预热完成: ok=$ok 耗时=${cost}ms")
        }.apply { name = "KwsWarmup"; isDaemon = true }.start()
        LogUtils.i("VoiceService", "KWS 预热线程已启动（后台加载模型，完成后唤醒才生效）")

        // 初始化录音保存工具（保存最近10条录音，方便回听判断录音质量）
        AudioSaver.init(this)

        // 初始化百度语音识别管理器（有网络且配置了 Key 时优先使用百度，识别率更高）
        baiduAsrManager = BaiduAsrManager.getInstance(this)
        if (baiduAsrManager.isConfigured()) {
            LogUtils.i("VoiceService", "百度语音已配置，有网络时优先使用百度识别")
        } else {
            LogUtils.i("VoiceService", "百度语音未配置，使用离线 sherpa-onnx 识别")
        }

        // 预加载 sherpa-onnx 语音识别模型（后台线程，不阻塞服务启动）
        // 这样第一次唤醒识别时不需要等 2-3 秒模型加载，车机上从唤醒到录音可从 5 秒降到 1 秒内
        scope.launch(Dispatchers.IO) {
            try {
                val modelDir = ModelManager.findAsrModelDir(this@VoiceAssistantService)
                if (modelDir != null) {
                    SpeechRecognizer.preload(modelDir)
                    LogUtils.i("VoiceService", "sherpa-onnx 模型预加载完成: ${modelDir.name}")
                } else {
                    LogUtils.w("VoiceService", "sherpa-onnx 模型目录未找到，跳过预加载")
                }
            } catch (e: Exception) {
                LogUtils.e("VoiceService", "sherpa-onnx 模型预加载失败", e)
            }
        }

        intentParser = IntentParser(this)
        skillExecutor = SkillExecutor(this)
        placeMatcher = PlaceMatcher.getInstance(this)
        ttsEngine = TtsEngine(this).apply {
            listener = object : TtsEngine.Listener {
                override fun onSpeakStart() {
                    currentState = State.SPEAKING
                }

                override fun onSpeakDone() {
                    // 如果已经是 IDLE 且没有待处理标志，说明是重复回调，忽略
                    // 注意：pendingNavIntent 和 pendingExternalNavPause 也是待处理标志，不能忽略
                    if (currentState == State.IDLE && !isWakePromptSpeaking && !isRetryListening
                        && !isNetworkRetryPromptSpeaking
                        && pendingNavIntent == null && !pendingExternalNavPause) {
                        return
                    }
                    // 如果是唤醒提示音（"主人您请说"）刚说完，开始录音识别用户指令
                    if (isWakePromptSpeaking) {
                        isWakePromptSpeaking = false
                        LogUtils.d("VoiceService", "唤醒提示音播报完成，开始录音识别")
                        // 延迟 50ms 再开始录音，确保 TTS 完全停止，不被录进语音指令
                        // 录音时其他声音降到0（静音），提高识别准确率
                        mainHandler.postDelayed({
                            muteMediaVolume()
                            startRecognition()
                        }, 50)
                        return
                    }
                    // 如果是"没听懂，请重说"刚说完，直接重新监听（不需要唤醒词）
                    if (isRetryListening) {
                        isRetryListening = false
                        LogUtils.d("VoiceService", "没听懂提示音播报完成，重新开始录音识别")
                        // 延迟 50ms 再开始录音，确保 TTS 完全停止
                        // 录音时其他声音降到0（静音），提高识别准确率
                        mainHandler.postDelayed({
                            muteMediaVolume()
                            startRecognition()
                        }, 50)
                        return
                    }
                    // 如果是"网络不好，请再说一遍"刚说完，启动离线识别（用户会重说）
                    // 注：若 5 秒兜底已抢先启动离线识别，startRecognitionOffline() 的
                    // offlineRecognitionActive 互斥标志会拦截重复启动，无副作用
                    if (isNetworkRetryPromptSpeaking) {
                        isNetworkRetryPromptSpeaking = false
                        LogUtils.d("VoiceService", "网络提示播报完成，开始离线识别")
                        // 延迟 50ms 再开始录音，确保 TTS 完全停止，不被录进语音
                        mainHandler.postDelayed({
                            muteMediaVolume()
                            startRecognitionOffline()
                        }, 50)
                        return
                    }
                    // 正常回复播报完成
                    currentState = State.IDLE
                    // ★ 如果有待执行的导航意图（TTS播完后再拉起高德），先执行拉起高德
                    pendingNavIntent?.let { navIntent ->
                        LogUtils.i("VoiceService", "TTS 播报完成，拉起导航")
                        pendingNavIntent = null
                        try {
                            val result = skillExecutor.execute(navIntent)
                            if (result.needsMicPause) {
                                pendingExternalNavPause = true
                                LogUtils.i("VoiceService", "导航应用支持语音选择，TTS播完后将暂停唤醒监听给导航让麦")
                            }
                        } catch (e: Exception) {
                            LogUtils.w("VoiceService", "拉起导航失败: ${e.message}")
                        }
                    }
                    // 如果拉起了支持语音选择的导航，暂停唤醒监听给导航让麦；否则直接恢复
                    if (pendingExternalNavPause) {
                        pendingExternalNavPause = false
                        pauseWakeForExternalNav()
                    } else {
                        resumeWake()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // 服务停止时确保恢复媒体音量
                restoreMediaVolume()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_WAKE_TRIGGER -> {
                if (currentState == State.IDLE) {
                    onWakeWord()
                }
                return START_STICKY
            }
        }
        startForegroundCompat()
        currentState = State.IDLE
        resumeWake()
        try {
            LogUtils.d("VoiceAssistant", "启动悬浮窗服务...")
            FloatViewService.start(this)
        } catch (e: Exception) {
            LogUtils.w("VoiceAssistant", "启动悬浮窗服务失败: ${e.message}")
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification(getString(R.string.notification_running))
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        // 点常驻通知进设置页。桌面图标（QuickStartActivity）现在只负责叫出悬浮球，
        // 所以进设置页的常规入口是"长按悬浮球"和"点这条通知"。
        val settingsIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    // ---------- 唤醒监听 ----------
    /**
     * 拉起支持语音选择的导航后，暂停唤醒监听，给导航让出麦克风。
     * 导航要自己开麦听用户说"选1"，如果我们还占着麦克风，导航听不到。
     * 30秒后自动恢复唤醒监听，或用户点击悬浮球提前恢复（调用 cancelExternalNavPause()）。
     */
    private fun pauseWakeForExternalNav() {
        LogUtils.i("VoiceService", "拉起外部导航，暂停唤醒监听 ${EXTERNAL_NAV_PAUSE_MS}ms（给导航让出麦克风）")
        stopWakeListening()
        externalNavPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        externalNavPauseRunnable = null
        currentState = State.IDLE

        externalNavPauseRunnable = Runnable {
            LogUtils.i("VoiceService", "外部导航暂停时间到，恢复唤醒监听")
            externalNavPauseRunnable = null
            resumeWake()
        }
        mainHandler.postDelayed(externalNavPauseRunnable!!, EXTERNAL_NAV_PAUSE_MS)
    }

    /**
     * 取消外部导航暂停，立即恢复唤醒监听。
     * 用户点击悬浮球手动唤醒时调用（FloatViewService.triggerWake() 里调用）。
     *
     * 特殊处理：如果TTS正在播报导航（pendingNavIntent != null），停止TTS让onSpeakDone()
     * 立即执行导航——用户点击悬浮球是"别啰嗦了直接导"，不是"取消导航"。
     */
    fun cancelExternalNavPause() {
        val wasPending = pendingExternalNavPause

        // ★ 如果有待执行的导航意图且 TTS 正在播报，停止 TTS，让 onSpeakDone() 正常执行导航
        if (pendingNavIntent != null && currentState == State.SPEAKING) {
            LogUtils.i("VoiceService", "用户手动唤醒，停止 TTS，立即执行导航（不清 pendingNavIntent）")
            try {
                ttsEngine.stopSpeaking()  // 会触发 onSpeakDone()，执行 pendingNavIntent + 按需暂停
            } catch (e: Exception) {
                LogUtils.w("VoiceService", "停止 TTS 失败，手动执行导航: ${e.message}")
                pendingNavIntent?.let { navIntent ->
                    try {
                        val result = skillExecutor.execute(navIntent)
                        if (result.needsMicPause) pendingExternalNavPause = true
                    } catch (e2: Exception) {
                        LogUtils.w("VoiceService", "拉起导航失败: ${e2.message}")
                    }
                    pendingNavIntent = null
                }
                if (pendingExternalNavPause) {
                    pendingExternalNavPause = false
                    pauseWakeForExternalNav()
                } else {
                    currentState = State.IDLE
                    resumeWake()
                }
            }
            return
        }

        // 没有待执行的导航意图，正常取消外部导航暂停
        pendingExternalNavPause = false
        pendingNavIntent = null

        if (externalNavPauseRunnable != null) {
            mainHandler.removeCallbacks(externalNavPauseRunnable!!)
            externalNavPauseRunnable = null
            LogUtils.i("VoiceService", "用户手动唤醒，取消外部导航暂停，立即恢复唤醒监听")
            resumeWake()
        } else if (wasPending) {
            LogUtils.i("VoiceService", "用户手动唤醒，取消待执行的外部导航暂停（TTS播报中）")
            // 加超时兜底：5秒内如果 onSpeakDone 没触发，主动恢复
            mainHandler.postDelayed({
                if (currentState == State.SPEAKING && !isWakePromptSpeaking && !isRetryListening && !pendingExternalNavPause) {
                    LogUtils.w("VoiceService", "TTS 播报超时，主动恢复唤醒监听")
                    currentState = State.IDLE
                    resumeWake()
                }
            }, 5000)
        }
    }

    private fun resumeWake() {
        if (recognitionJob?.isActive == true) return
        scheduleSubtitleClear(5000)
        startWakeListening()
    }

    private fun startWakeListening() {
        LogUtils.i("WakeState", "startWakeListening: isWakeListening=$isWakeListening, state=$currentState")
        mainHandler.removeCallbacks(wakeRestartRunnable)  // ★ 已经在启动了，取消待执行的重试
        if (isWakeListening) return
        if (!wakeWordEngine.isLoaded) {
            // ★ 懒加载模式：构造后引擎未加载是正常状态，唤醒线程启动后首次 process() 自动加载模型。
            //   仅当已尝试加载且失败（errorMessage != null）才阻止启动。
            if (wakeWordEngine.getErrorMessage() != null) {
                LogUtils.e("VoiceService", "唤醒引擎加载失败: ${wakeWordEngine.getErrorMessage()}，无法启动")
                return
            }
            LogUtils.d("VoiceService", "唤醒引擎懒加载（首次唤醒时加载 KWS 模型）")
        }
        isWakeListening = true
        // ★ 竞态修复：先赋值再 start。原写法 `WakeAudioThread().apply { start() }` 是先 start 后赋值，
        //   若线程 start 后立即早退（minBufSize<=0 / AudioRecord 初始化失败等），resetWakeStateIfCurrent(this)
        //   可能读到 wakeAudioThread 尚为 null/旧值 → === 比较失败 → isWakeListening 不复位，
        //   随后主线程把已死的线程赋给 wakeAudioThread → 唤醒永久失效（isWakeListening=true 但线程已死）。
        val thread = WakeAudioThread()
        wakeAudioThread = thread
        thread.start()
        LogUtils.d("VoiceService", "唤醒监听已启动")
    }

    private fun stopWakeListening() {
        LogUtils.i("WakeState", "stopWakeListening: isWakeListening=$isWakeListening, state=$currentState")
        isWakeListening = false
        val thread = wakeAudioThread
        thread?.interrupt()
        // 等待线程完全结束（最多等待2秒），防止 onDestroy 中关闭 session 后线程还在访问
        try {
            thread?.join(2000)
        } catch (_: InterruptedException) {
        }
        wakeAudioThread = null
        LogUtils.d("VoiceService", "唤醒监听已停止")
    }

    // 唤醒音频采集与推理线程
    private inner class WakeAudioThread : Thread("WakeAudioThread") {
        override fun run() {
            // ★ 2026-11-19：唤醒线程是实时音频任务，默认优先级会被 UI/TTS/百度 SDK 抢占。
            //   实测 KWS 推理 p90 达 240ms（帧长仅 100ms），提到 URGENT_AUDIO 减少调度抖动。
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            // 重置冷启动跳过计数，跳过麦克风刚启动时的爆音
            wakeWordEngine.resetSkipCounter()

            // 音乐播放状态检测：每50帧检查一次，播放中时提高唤醒阈值
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            if (minBufSize <= 0) {
                LogUtils.e("WakeAudioThread", "无效的音频参数")
                resetWakeStateIfCurrent(this)
                return
            }

            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,  // 对齐原厂：MIC模式，VOICE_RECOGNITION无实际增益
                sampleRate,
                channelConfig,
                audioFormat,
                maxOf(minBufSize * 8, 256_000)  // minBuf*8，最小256KB（约8秒缓冲），避免车机CPU慢导致ring buffer溢出丢帧
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                LogUtils.e("WakeAudioThread", "AudioRecord 初始化失败（麦克风可能被占用），${WAKE_START_RETRY_MS}ms 后重试")
                record.release()  // ★ 原实现漏了 release：AudioRecord 对象连同其 native 缓冲一起泄漏
                resetWakeStateIfCurrent(this)
                scheduleWakeRestart()
                return
            }

            // 流式 KWS 的块大小（0.1s = 1600 采样）。★ 2026-10-15：由整帧(16080)改小块，
            // 检测粒度从"帧末"降到"块末"——用户说完唤醒词约 0.1~0.2s 即触发，
            // 不再等整帧读满+整帧推理（此前"唤醒→提示音"体感 2~3s 的主因）。
            val frameSize = wakeWordEngine.chunkSamples
            if (frameSize <= 0) {
                LogUtils.e("WakeAudioThread", "无效的帧大小")
                record.release()
                resetWakeStateIfCurrent(this)
                return
            }

            val audioBuffer = ShortArray(frameSize)
            // ★ 关键：startRecording() 可能因为麦克风被占用而失败，需要重试
            // 场景：百度 SDK 刚释放麦克风，立即启动唤醒监听会失败，重试几次等待麦克风完全释放
            var startSuccess = false
            for (retry in 1..3) {
                try {
                    record.startRecording()
                    // 用 recordingState 判断是否启动成功（startRecording() 返回 Unit，不能直接比较返回值）
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        startSuccess = true
                        break
                    } else {
                        LogUtils.w("WakeAudioThread", "startRecording() 失败 (state=${record.recordingState})，第 $retry 次重试...")
                        Thread.sleep(200)
                    }
                } catch (e: Exception) {
                    LogUtils.w("WakeAudioThread", "startRecording() 异常: ${e.message}，第 $retry 次重试...")
                    Thread.sleep(200)
                }
            }
            if (!startSuccess) {
                LogUtils.e("WakeAudioThread", "AudioRecord 启动失败（重试3次均失败），麦克风可能被其他应用占用；${WAKE_START_RETRY_MS}ms 后重试")
                record.release()
                resetWakeStateIfCurrent(this)
                scheduleWakeRestart()
                return
            }
            // 初始化音频降噪（系统降噪 + 高通滤波器）
            // ★ 审计 #4 修复：AudioNoiseReducer.create() 移到 startRecording() 成功之后创建——
            // 修复前在 start 之前创建，audioSessionId 尚处未激活状态，AEC/AGC 可能拿不到有效会话而静默失效。
            val noiseReducer = AudioNoiseReducer.create(record)
            LogUtils.d("WakeAudioThread", "开始录音，帧大小=$frameSize")

            var frameCostCount = 0
            var partialReadCount = 0
            try {
                while (isWakeListening && !isInterrupted()) {
                    val tRead0 = SystemClock.elapsedRealtime()
                    val read = record.read(audioBuffer, 0, frameSize, AudioRecord.READ_BLOCKING)
                    val tRead1 = SystemClock.elapsedRealtime()
                    if (read < 0) {
                        LogUtils.e("WakeAudioThread", "AudioRecord.read() 错误: $read，退出循环")
                        break
                    }
                    if (read in 1 until frameSize) {
                        // ★ 2026-11-18 诊断：read 返回不足一帧本身就是线索（缓冲不足 / 驱动速率异常）
                        partialReadCount++
                    }
                    if (read == frameSize) {
                        // ★ 2026-11-18：模型仍在后台预热时只丢帧、不阻塞，
                        //   避免录音线程卡在模型加载上导致环形缓冲溢出
                        if (!wakeWordEngine.isLoaded) continue
                        // 音乐动态阈值保护已禁用（用户反馈会导致唤不醒）
                        // 保持固定阈值0.18，误唤醒靠AEC+RNNoise+高通滤波解决
                        // 应用降噪处理（高通滤波，去除低频发动机噪音）
                        // ★ 2026-10-15 实测：唤醒线程开着 RNNoise 时每帧处理 1.5~1.9s（帧长仅 1.005s），
                        //   线程欠实时 → 用户喊完唤醒词到 TRIGGER 排队 1~2.5s。RNNoise 是唤醒线程最重负载，
                        //   关闭后帧率有望回到 ~1s，显著缩短"唤醒→提示音"延迟。误唤醒此前反馈"没有"，
                        //   余量足够；保留高通滤波+AEC 兜底。
                        noiseReducer.process(audioBuffer, read, enableRnNoise = false)
                        val tDenoise = SystemClock.elapsedRealtime()
                        // processChunk 可能在 service 销毁时访问已关闭的 session，捕获异常防止线程崩溃
                        val result = try {
                            wakeWordEngine.processChunk(audioBuffer)
                        } catch (e: IllegalStateException) {
                            LogUtils.w("WakeAudioThread", "session 已关闭，停止处理: ${e.message}")
                            break
                        } catch (e: Exception) {
                            LogUtils.w("WakeAudioThread", "处理异常: ${e.message}")
                            continue
                        }
                        val tKws = SystemClock.elapsedRealtime()
                        frameCostCount++
                        if (frameCostCount % 10 == 0) {
                            // ★ 2026-11-18 诊断：把每次读/降噪/推理的耗时分开，定位"欠实时"到底卡在哪一段
                            LogUtils.d("WakeAudioThread", "[FrameCost] read=${tRead1 - tRead0}ms denoise=${tDenoise - tRead1}ms kws=${tKws - tDenoise}ms total=${tKws - tRead0}ms partial=$partialReadCount")
                        }
                        if (result != null && result.wakeWord != null) {
                            LogUtils.i("WakeAudioThread", "唤醒词检测到: ${result.wakeWord} (${result.probability})")
                            // 触发唤醒回调
                            mainHandler.post {
                                if (currentState == VoiceAssistantService.State.IDLE) {
                                    onWakeWord()
                                } else {
                                    // 唤醒被丢弃：当前正在 TTS/识别中，不重启监听。
                                    // 线程 break 后 finally 会重置 isWakeListening=false。
                                    // 当前流程走完后，resumeWake() 会自动重启监听。
                                    LogUtils.d("WakeAudioThread", "唤醒被丢弃（当前状态=${currentState}），等当前流程结束后自动恢复监听")
                                }
                            }
                            // 唤醒后直接退出循环，让线程自然结束
                            // （不要 sleep，否则 onWakeWord→stopWakeListening→join 会阻塞主线程最多2秒）
                            break
                        }
                    }
                }
            } catch (e: InterruptedException) {
                // 正常退出
            } finally {
                try { record.stop() } catch (_: Exception) {}
                record.release()
                noiseReducer.release()
                // 线程退出时重置监听状态（与早退分支共用同一个出口，避免漏掉某条路径）：
                // - 正常唤醒：onWakeWord→stopWakeListening 已清理，此处 if 为 false 不重复
                // - 唤醒被丢弃：此处负责清理，resumeWake 后续会重启
                resetWakeStateIfCurrent(this)
                LogUtils.d("WakeAudioThread", "录音线程结束")
            }
        }
    }

    // ---------- 音量控制（已移到 AudioFocusManager） ----------
    private fun muteMediaVolume() = audioFocusManager.muteMediaVolume()
    private fun restoreMediaVolume() = audioFocusManager.restoreMediaVolume()

    // ---------- 唤醒触发 ----------
    private fun onWakeWord() {
        LogUtils.i("WakeState", "onWakeWord: state=$currentState, isWakeListening=$isWakeListening")
        if (currentState != State.IDLE) return
        // 每次唤醒都重置连续没说话的计数
        noSpeechRetryCount = 0
        // 清除旧字幕
        FloatViewService.updateSubtitle("")
        mainHandler.removeCallbacks(clearSubtitleRunnable)
        // 停止唤醒监听
        stopWakeListening()

        // 注意：TTS播报前会恢复音量，让用户听到提示音
        // （已删除开头的 muteMediaVolume()，因为后面马上 restoreMediaVolume()，中间无作用）
        if (ttsEngine.isReady) {
            // 优先直放预置 wav（绕开 TTS 合成与路由，首字延迟最低）；
            // 失败（资源缺失 / AudioTrack 创建失败）再回退 TTS 合成播报。
            restoreMediaVolume()
            // 立即切换悬浮窗为聆听状态（视觉提示，不用等播报完）
            currentState = State.LISTENING
            isWakePromptSpeaking = true
            val playedWav = ttsEngine.playWakePrompt()
            if (!playedWav) {
                ttsEngine.speak(getString(R.string.tts_wake_prompt))
            }
            // 日志直接取资源文本，避免再出现"文案改了、日志还是旧词"这种排查误导
            LogUtils.d(
                "VoiceService",
                "唤醒提示：" + (if (playedWav) "wav直放" else "TTS播报") +
                    "'" + getString(R.string.tts_wake_prompt) + "'，播报完成后开始录音"
            )
        } else {
            // TTS 不可用：兜底用哔哔声提示音
            LogUtils.w("VoiceService", "TTS不可用，使用哔哔声作为唤醒提示")
            // 恢复系统音量到原始值，保证哔哔声够大
            restoreMediaVolume()
            playWakeBeep()
            // 延迟 550ms 再开始录音，确保两声提示音都播放完毕
            // 开始录音前再次降低音量，专注听用户说话
            mainHandler.postDelayed({
                muteMediaVolume()
                startRecognition()
            }, 550)
        }
    }

    /**
     * 播放唤醒提示音：短促响亮的"哔哔"两声
     * 使用系统 ToneGenerator，无需额外音频资源
     * 使用媒体音量通道（车机上媒体音量是主要通道，用户可调节）
     * 播放前检查媒体音量，如果为0则临时调到30%
     */
    private fun playWakeBeep() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            LogUtils.d("VoiceService", "媒体音量: $currentVolume/$maxVolume")

            // 如果媒体音量为0，临时调到30%，确保能听到提示音
            var restoredVolume = -1
            if (currentVolume == 0 && maxVolume > 0) {
                restoredVolume = currentVolume
                val tempVolume = (maxVolume * 0.3).toInt().coerceAtLeast(1)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, tempVolume, 0)
                LogUtils.d("VoiceService", "媒体音量为0，临时调到: $tempVolume")
            }

            if (toneGenerator == null) {
                // 使用媒体音量通道，音量 100%（最大）
                toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
            }
            // 播放第一声：TONE_PROP_BEEP 是响亮的"哔"声，时长 200ms（增加时长确保能听到）
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
            // 200ms 后播放第二声（间隔 100ms）
            mainHandler.postDelayed({
                try {
                    toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
                } catch (_: Exception) {}
            }, 300)

            // 播放完成后恢复原来的音量（如果临时调整过）
            if (restoredVolume >= 0) {
                mainHandler.postDelayed({
                    try {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, restoredVolume, 0)
                        LogUtils.d("VoiceService", "恢复媒体音量: $restoredVolume")
                    } catch (_: Exception) {}
                }, 800)
            }
        } catch (e: Exception) {
            LogUtils.w("VoiceService", "播放提示音失败: ${e.message}")
        }
    }

    // ---------- 语音识别 ----------


    /**
     * 识别入口：根据网络状态自动选择识别路径
     * - 有网络且百度已配置 → 百度在线识别（百度自己开麦录音，避免麦克风冲突）
     * 无网络或百度未配置 → sherpa-onnx 离线识别（我们自己录音 + sherpa-onnx 识别）
     */
    private fun startRecognition() {
        // ★ 服务已销毁则直接返回。否则销毁后仍在主线程排队的 50ms 延迟任务
        // （onSpeakDone 里 post 的 muteMediaVolume() + startRecognition()）会在服务
        // 销毁后重新拉起识别：音量被再次静音、百度 SDK 被重新 init() 出僵尸会话并抢麦。
        if (serviceDestroyed) return
        // 正常启动识别时，重置"在线失败回退离线"标志位
        isFallbackFromOnline = false
        // ★ 网络连通性决策：不"假设网络通"。
        // 缓存有效 → 直接用缓存结果（无延迟）；
        // 缓存无效 → IO 线程同步探测一次（最多2秒，不阻塞主线程），用真实结果决策：
        //   网络不通 → 直接走离线（不再白等百度在线超时/失败）；
        //   网络通   → 走在线，失败仍会自动回退离线（已有机制）。
        // 探测结果写入缓存（"不通"为60秒负缓存），后续唤醒直接复用；
        // 60秒后负缓存过期重新检测，网络恢复后自动回到在线。
        val hasNetwork = networkMonitor.isAvailable()
        if (!hasNetwork) {
            // 没连网：直接离线，不试在线
            networkMonitor.markUnavailable()
            startRecognitionOffline()
            return
        }
        if (networkMonitor.isCacheValid()) {
            decideRecognitionPath(networkMonitor.isReachable())
            return
        }
        // 无有效缓存 → IO 线程同步探测后回到主线程决策
        scope.launch(Dispatchers.IO) {
            // ★ 服务销毁时 scope 会 cancel 本协程，此处显式检查避免探测期间服务已销毁
            if (!isActive) return@launch
            val canReachInternet = networkMonitor.probeNow()
            withContext(Dispatchers.Main) {
                decideRecognitionPath(canReachInternet)
            }
        }
    }

    /**
     * 根据网络连通性结果决定走在线还是离线识别。
     * @param canReachInternet 是否能访问外网（已由 NetworkMonitor 探测/缓存得出）
     */
    private fun decideRecognitionPath(canReachInternet: Boolean) {
        // 连续在线失败超过阈值时，暂时降级为离线（避免每次都要等在线超时/失败）
        // 适用于：Key错误、网络不通（WiFi已连接但无外网）等场景
        if (consecutiveOnlineFailures >= MAX_CONSECUTIVE_ONLINE_FAILURES) {
            val elapsed = if (onlineDowngradeAt == 0L) 0L else SystemClock.elapsedRealtime() - onlineDowngradeAt
            if (onlineDowngradeAt == 0L) onlineDowngradeAt = SystemClock.elapsedRealtime()
            if (elapsed < ONLINE_DOWNGRADE_RETRY_MS) {
                LogUtils.w("VoiceService", "连续在线识别失败 ${consecutiveOnlineFailures} 次，暂时降级为离线识别（${(ONLINE_DOWNGRADE_RETRY_MS - elapsed) / 1000}s 后重新尝试在线）")
                sendRecognitionLog("⚠️ 连续在线失败${consecutiveOnlineFailures}次，暂时使用离线识别")
                startRecognitionOffline()
                return
            }
            // ★ 降级已满重试窗口：清零计数，放行一次在线尝试（见字段 onlineDowngradeAt 的说明）
            LogUtils.i("VoiceService", "离线降级已持续 ${elapsed / 1000}s，重新尝试一次在线识别")
            sendRecognitionLog("🔄 重新尝试在线识别")
            consecutiveOnlineFailures = 0
            onlineDowngradeAt = 0L
        }
        // 配置验证状态（三态）：
        //   ok       = 测试连接通过 → 走在线
        //   error    = 测试连接失败 → 直接走离线（不浪费时间在在线）
        //   untested = 未测试或修改了配置 → 走在线，失败了自动降级（连续失败3次后暂时离线）
        val configStatus = baiduAsrManager.getConfigStatus()
        // 决定是否走在线：配置已配置 + 能访问外网 + 配置状态不是 error
        // （untested 和 ok 都可以走在线，untested 失败后会自动降级）
        val canUseOnline = baiduAsrManager.isConfigured() && canReachInternet &&
                configStatus != BaiduAsrManager.CONFIG_STATUS_ERROR
        if (canUseOnline) {
            startRecognitionOnline()
        } else {
            when {
                !baiduAsrManager.isConfigured() -> {
                    LogUtils.d("VoiceService", "百度语音未配置，使用 sherpa-onnx 离线识别")
                }
                !canReachInternet -> {
                    LogUtils.w("VoiceService", "网络已连接但无法访问外网，使用 sherpa-onnx 离线识别")
                    sendRecognitionLog("⚠️ 网络不通，使用离线识别")
                }
                configStatus == BaiduAsrManager.CONFIG_STATUS_ERROR -> {
                    LogUtils.w("VoiceService", "百度配置验证失败（请在设置页重新测试连接），使用 sherpa-onnx 离线识别")
                    sendRecognitionLog("⚠️ 配置错误，使用离线识别")
                }
            }
            startRecognitionOffline()
        }
    }

    /**
     * 百度在线识别（让百度自己开麦录音）
     *
     * 为什么要让百度自己录？
     * 车机只有一个麦克风，任何时刻只能被一个 AudioRecord 占用。
     * 如果我们自己开 AudioRecord 录音，同时百度 SDK 也想开麦，就会冲突：
     *   AudioRecord: start() status -38
     *   ASREngine: errorCode : 3001 desc : Recorder open failed
     *
     * 正确流程：
     *   唤醒阶段：我们的 AudioRecord 占麦（用于唤醒词检测）
     *       ↓ 检测到唤醒词
     *   识别阶段：先 stopWakeListening() 释放麦克风
     *       ↓
     *   百度 SDK 开麦、自己录、自己 VAD、自己识别
     *       ↓ 百度 asr.finish → 拿到结果
     *   handleText(result)
     *       ↓ 处理完成
     *   resumeWake()，重新开唤醒线程
     *
     * 和百度官方 Demo 完全一致。
     */
    private fun startRecognitionOnline() {
        // ★ 先取消上一次的超时定时器，避免连续调用导致旧超时误触发
        onlineTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        onlineTimeoutRunnable = null
        // 停止唤醒监听，释放麦克风给百度 SDK
        stopWakeListening()
        currentState = State.LISTENING
        LogUtils.i("VoiceService", "启动百度在线识别（百度自录）")
        sendRecognitionLog("🌐 百度在线识别启动（百度自录）")

        // 重置结果接收标志
        onlineResultReceived = false

        // ★ 超时保护：网络不通时百度 SDK 可能一直不返回回调，15秒后自动回退离线
        val timeoutRunnable = Runnable {
            if (!onlineResultReceived) {
                onlineResultReceived = true  // ★ 超时已处理，屏蔽晚到的百度回调，避免重复触发回退
                LogUtils.w("VoiceService", "百度在线识别超时（${ONLINE_RECOGNITION_TIMEOUT_MS}ms未返回），自动回退到离线识别")
                sendRecognitionLog("⚠️ 在线识别超时，自动回退到离线识别")
                // ★ 修复：立即 cancel 百度会话，释放 isRecognizing 占用，
                // 否则 SDK 内部 20 秒超时前，下一次唤醒的在线识别会被 startStreamingRecognition 拒绝
                baiduAsrManager.cancel()
                handleOnlineFailure()
            }
        }
        onlineTimeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, ONLINE_RECOGNITION_TIMEOUT_MS)

        // ★ partial 心跳：百度仍在出中间结果（用户开口晚/说话慢/VAD静默判定延迟）时
        // 重置超时计时。只有"6秒内完全无任何回调"才判超时回退，避免误判"网络不好"。
        baiduAsrManager.onPartialListener = {
            mainHandler.post {
                if (!onlineResultReceived) {
                    onlineTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    mainHandler.postDelayed(timeoutRunnable, ONLINE_RECOGNITION_TIMEOUT_MS)
                }
            }
        }

        // 百度自己开麦、自己 VAD、自己识别
        baiduAsrManager.startStreamingRecognition { result ->
            mainHandler.post {
                // 识别结束：清理 partial 心跳，防止迟到事件重置超时
                baiduAsrManager.onPartialListener = null
                // 已经收到结果（或超时已处理），不再重复处理
                if (onlineResultReceived) return@post
                onlineResultReceived = true
                // 取消超时定时器
                onlineTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                onlineTimeoutRunnable = null

                if (!result.isNullOrEmpty()) {
                    LogUtils.i("VoiceService", "百度在线识别成功: '$result'")
                    sendRecognitionLog("✅ 百度识别: $result")
                    // 在线识别成功，重置连续失败计数与降级时刻
                    consecutiveOnlineFailures = 0
                    onlineDowngradeAt = 0L
                    handleText(result)
                } else {
                    LogUtils.w("VoiceService", "百度在线识别失败或结果为空，自动回退到离线识别")
                    sendRecognitionLog("⚠️ 百度识别失败，自动回退到离线识别")
                    handleOnlineFailure()
                }
            }
        }
    }

    /**
     * 处理在线识别失败：增加失败计数，回退到离线识别
     */
    private fun handleOnlineFailure() {
        // 增加连续失败计数
        consecutiveOnlineFailures++
        LogUtils.w("VoiceService", "连续在线失败次数: $consecutiveOnlineFailures / $MAX_CONSECUTIVE_ONLINE_FAILURES")
        // ★ 标记：本次是在线失败回退离线，防止离线失败后又重试在线导致无限循环
        isFallbackFromOnline = true
        // ★ 播报"网络不好，请再说一遍"：
        // 用户第一遍语音已被在线识别录走丢弃（超时/失败），需要用户重说。
        // TTS 播报（约1-2秒）天然覆盖了原 800ms 的"等百度释放麦克风"窗口，
        // 播报完成（onSpeakDone）后再启动离线录音，避免把提示音录进识别音频。
        isNetworkRetryPromptSpeaking = true
        // ★ 区分失败类型：百度"未找到有效语音"（说话太轻/太短）→ "没有听清"；
        // 其他（超时/断连/鉴权）→ "网络不好"。避免网络正常时误导用户。
        val noSpeech = baiduAsrManager.lastFailedNoSpeech
        if (noSpeech) {
            LogUtils.i("VoiceService", "没听清，播报'请再说一遍'提示后开始离线识别")
        } else {
            LogUtils.i("VoiceService", "网络不好，播报'请再说一遍'提示后开始离线识别")
        }
        ttsEngine.speak(getString(if (noSpeech) R.string.tts_not_heard else R.string.tts_network_retry_prompt))
        // ★ 超时兜底：若 onSpeakDone 未回调（TTS引擎异常），5秒后仍启动离线识别，避免卡死。
        // 注意：不清 isNetworkRetryPromptSpeaking —— 若兜底已启动离线（互斥标志拦截重复），
        // 迟到的 onSpeakDone 走网络分支再调 startRecognitionOffline() 会被 offlineRecognitionActive 拦住。
        mainHandler.postDelayed({
            if (isNetworkRetryPromptSpeaking) {
                LogUtils.w("VoiceService", "网络提示播报超时（5秒未收到onSpeakDone），直接启动离线识别")
                startRecognitionOffline()
            }
        }, 5000)
    }

    /**
     * sherpa-onnx 离线识别（我们自己录音 + sherpa-onnx 识别）
     * 用于无网络或百度未配置时的降级方案。
     */
    private fun startRecognitionOffline() {
        // ★ 防止重复启动：在线失败可能触发多次回退（如超时 + 失败回调先后到达），
        // 若已有离线识别在运行则忽略，避免两个 AudioRecord 并发录音（第二个 start() 会 -38）
        if (offlineRecognitionActive) {
            LogUtils.d("VoiceService", "离线识别已在运行，忽略重复启动")
            return
        }
        offlineRecognitionActive = true
        val mySessionId = ++recognitionSessionId  // 本次识别会话ID
        // 重置本次识别的开口标志
        hasSpeechStartedThisSession = false
        // 重置本次录音的 RMS 峰值（设置页显示峰值，下次录音开始时重置）
        peakRms = 0
        // ★★★ 必须重置百度流式识别相关标志！否则上次的 true 会残留，
        // 导致第二轮识别一启动就立即 break，什么都录不到。
        shouldStopRecording.set(false)
        speechEndedAt = 0L
        val modelDir = ModelManager.findAsrModelDir(this)
        if (modelDir == null) {
            // ★ 修复：modelDir==null 分支必须复位互斥标志，
            // 否则 offlineRecognitionActive 永远为 true，之后所有离线识别都被永久拦截
            offlineRecognitionActive = false
            ttsEngine.speak(getString(R.string.tts_model_unavailable))
            resumeWake()
            return
        }
        recognitionJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            // 使用自由听写模式（不限制 Grammar 词表）
            val recognizer = try {
                SpeechRecognizer.create(modelDir)
            } catch (e: Exception) {
                // ★ 兜底：create 抛异常（模型损坏/资源不足）也必须复位互斥标志并恢复唤醒，
                // 否则 offlineRecognitionActive 永久为 true，后续所有离线识别被拦截
                LogUtils.e("VoiceService", "创建离线识别器失败: ${e.message}", e)
                offlineRecognitionActive = false
                withContext(Dispatchers.Main) { resumeWake() }
                return@launch
            }
            val minBuf = AudioRecord.getMinBufferSize(
                SpeechRecognizer.SAMPLE_RATE.toInt(),
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                // ★ 修复：此 return@launch 在主循环 try-finally 之前，finally 不会执行，
                // 必须显式复位互斥标志，否则后续所有离线识别被永久拦截（与 modelDir==null 同类泄漏）
                offlineRecognitionActive = false
                try { recognizer.release() } catch (_: Exception) {}
                withContext(Dispatchers.Main) { resumeWake() }
                return@launch
            }
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,  // 对齐原厂：MIC模式，VOICE_RECOGNITION无实际增益
                    SpeechRecognizer.SAMPLE_RATE.toInt(),
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 8, 256_000)  // minBuf*8，最小256KB（约8秒缓冲）
                )
            } catch (e: Exception) {
                LogUtils.e("VoiceService", "AudioRecord 创建失败: ${e.message}")
                offlineRecognitionActive = false  // ★ 复位互斥标志，避免永久拦截后续离线识别
                withContext(Dispatchers.Main) { resumeWake() }
                return@launch
            }
            // ★ 初始化/运行段统一保护：AudioNoiseReducer.create()/startRecording() 原先在 try 外，
            // 抛异常会绕过 finally 导致 offlineRecognitionActive 永久卡 true（与 modelDir==null/minBuf<=0 同类泄漏），
            // 统一由协程体末尾的 catch 清理并恢复唤醒
            try {
                // ★ 提前登记：record 一旦创建成功，onDestroy 即可 stop 中断阻塞的 read
                activeRecord = record
                activeRecognizer = recognizer

            currentState = State.LISTENING
            lastPartialText = ""
            record.startRecording()
            LogUtils.d("VoiceService", "开始录音识别")
            sendRecognitionLog("🎙️ 开始录音识别")
            // 初始化音频降噪（系统降噪 + 高通滤波器）
            // ★ 审计 #4 修复：AudioNoiseReducer.create() 移到 startRecording() 成功之后——
            // 修复前在 start 之前创建，audioSessionId 尚处未激活状态，AEC/AGC 可能拿不到有效会话而静默失效。
            val recNoiseReducer = AudioNoiseReducer.create(record)
            activeNoiseReducer = recNoiseReducer

            // ===== 环境噪音采样，动态设定静音阈值 =====
            val warmupSamples = (NOISE_WARMUP_MS * SpeechRecognizer.SAMPLE_RATE / 1000).toInt()
            val warmupBuf = ShortArray(warmupSamples)
            try {
                record.read(warmupBuf, 0, warmupBuf.size)
            } catch (_: Exception) {
            }

            val noiseSampleCount = (NOISE_SAMPLE_MS * SpeechRecognizer.SAMPLE_RATE / 1000).toInt()
            val noiseBuf = ShortArray(noiseSampleCount)
            val noiseRead = try {
                record.read(noiseBuf, 0, noiseSampleCount)
            } catch (_: Exception) {
                -1
            }
            if (noiseRead > 0) {
                recNoiseReducer.process(noiseBuf, noiseRead, enableRnNoise = false)
                // ★ 端点检测用原始 RMS（不增益），避免偶尔的底噪尖峰误判
            }
            val ambientRms = if (noiseRead > 0) {
                SpeechRecognizer.calculateRms(noiseBuf, noiseRead)
            } else {
                SILENCE_RMS_MIN
            }
            val adaptiveSilenceThreshold = (ambientRms * NOISE_MULTIPLIER)
                .coerceIn(SILENCE_RMS_MIN, SILENCE_RMS_MAX)
            LogUtils.d("VoiceService",
                "环境噪音 RMS=${ambientRms.toInt()}（原始，未增益）, 自适应静音阈值=${adaptiveSilenceThreshold.toInt()}")
            sendRecognitionLog("📊 环境噪音RMS=${ambientRms.toInt()}, 阈值=${adaptiveSilenceThreshold.toInt()}")
            // =========================================

            // ★★★ 方案3：生产者-消费者模式，录音线程和识别线程分离 ★★★
            // 录音线程（生产者）：只做 record.read() + 入队，不做任何处理，避免阻塞导致丢帧
            // 识别线程（消费者，当前协程）：从队列取音频 + 所有处理（降噪/增益/sherpa-onnx识别/UI更新/端点检测）
            var queueFullCount = 0
            val audioQueue = java.util.concurrent.LinkedBlockingQueue<AudioFrame>(500)  // 约16秒缓冲，车机CPU慢时避免丢帧
            val recordingFinished = java.util.concurrent.atomic.AtomicBoolean(false)

            // ★ 录音线程（生产者）：只做录音和入队，极轻量，不会阻塞
            // ★ 修复：用当前协程的 launch（recognitionJob 的子协程），recognitionJob.cancel() 可级联取消录音线程；
            // 原 scope.launch 使 recordingJob 独立于 recognitionJob，cancel 不会级联
            val recordingJob = launch(Dispatchers.IO) {
                try {
                    val recordBuf = ShortArray(512)
                    while (!shouldStopRecording.get()) {
                        val n = record.read(recordBuf, 0, recordBuf.size, AudioRecord.READ_BLOCKING)
                        if (n <= 0) {
                            Thread.sleep(10)
                            continue
                        }
                        // 复制一份数据（recordBuf 会被复用）
                        val dataCopy = ShortArray(n)
                        System.arraycopy(recordBuf, 0, dataCopy, 0, n)
                        // 用 offer() + 100ms 超时，避免队列满时永久阻塞（理论死锁风险）
                        // 队列容量300帧（约10秒），实际很难满；如果真满了，丢弃这一帧并打日志
                        if (!audioQueue.offer(AudioFrame(dataCopy, n), 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            // 队列满日志降频：每20次打印一次，避免日志刷屏
                            queueFullCount++
                            if (queueFullCount % 20 == 0) {
                                LogUtils.w("VoiceService", "音频队列满，已丢弃 ${queueFullCount} 帧（车机CPU慢，识别处理跟不上录音）")
                            }
                        }
                    }
                } catch (e: Exception) {
                    LogUtils.w("VoiceService", "录音线程异常: ${e.message}")
                } finally {
                    recordingFinished.set(true)
                    // 放入结束帧，唤醒识别线程
                    audioQueue.offer(AudioFrame(ShortArray(0), 0))
                }
            }

            // ★ 识别循环（消费者，当前协程）：做所有处理
            val shortBuf = ShortArray(512)
            val byteBuf = ByteArray(1024)
            val startMs = SystemClock.elapsedRealtime()
            var lastPartial = ""
            var lastPartialUpdateMs = 0L
            var lastPartialChangeMs = SystemClock.elapsedRealtime()  // ★ VAD修复③：最后一次识别文本变化时间（结束判定要求 partial 稳定）
            var silenceDuration = 0L
            var consecutiveSilenceFrames = 0  // ★ 连续静音帧数（用于端点检测）
            var hasSpeechStarted = false
            var speechFrameCount = 0
            var finalText = ""
            val audioBuffer = java.io.ByteArrayOutputStream()

            try {
                loop@ while (true) {
                    // ★ 服务销毁或协程已取消时立即退出：本循环里的 audioQueue.poll()、
                    // record.read()、recognizer.feed() 全都不是挂起点，不检查就会在
                    // onDestroy 已 release 掉 recognizer/stream 之后继续 feed() ——
                    // 访问已释放的原生对象，可能直接 SIGSEGV（Java 层 catch 不住）。
                    if (serviceDestroyed || !isActive) break@loop
                    // 从队列取音频帧（阻塞等待，最多等100ms，避免队列空时卡死）
                    val frame = audioQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (frame == null) {
                        // 队列空，检查是否录音已结束
                        if (recordingFinished.get() && audioQueue.isEmpty()) {
                            break
                        }
                        continue
                    }
                    if (frame.length <= 0) {
                        // 结束帧
                        break
                    }
                    val n = frame.length
                    // 把数据复制到 shortBuf（后续处理会原地修改）
                    System.arraycopy(frame.data, 0, shortBuf, 0, n)

                    // 应用降噪处理（高通滤波 + RNNoise）
                    recNoiseReducer.process(shortBuf, n, enableRnNoise = false)

                    // ★ 端点检测用原始 RMS（先算 RMS，再增益）
                    val originalRms = SpeechRecognizer.calculateRms(shortBuf, n)
                    
                    // 给 sherpa-onnx 离线识别的音频：应用 asrGain
                    applyGain(shortBuf, n)

                    // ★ 保存加增益后的音频（和喂给识别器的完全一致）
                    val baiduBytes = ByteArray(n * 2)
                    shortsToBytes(shortBuf, n, baiduBytes)
                    audioBuffer.write(baiduBytes)

                    // 计算 RMS 能量（增益后，用于显示和峰值统计）
                    val rms = SpeechRecognizer.calculateRms(shortBuf, n)
                    currentRms = rms.toInt()
                    if (rms.toInt() > peakRms) {
                        peakRms = rms.toInt()
                    }
                    // ★ 端点检测用原始 RMS，避免增益后偶尔的底噪尖峰误判
                    val isSilence = originalRms < adaptiveSilenceThreshold

                    // 检测到连续3帧有效语音后，标记用户已开口
                    if (!hasSpeechStarted) {
                        if (!isSilence) {
                            speechFrameCount++
                            if (speechFrameCount >= 3) {
                                hasSpeechStarted = true
                                hasSpeechStartedThisSession = true
                                LogUtils.d("VoiceService", "检测到用户开口 (连续${speechFrameCount}帧非静音, RMS=${rms.toInt()})")
                                sendRecognitionLog("🗣️ 检测到开口 (连续${speechFrameCount}帧, RMS=${rms.toInt()})")
                            }
                        } else {
                            speechFrameCount = 0
                        }
                    }

                    // 转换为字节并喂给识别器
                    shortsToBytes(shortBuf, n, byteBuf)
                    val partial = recognizer.feed(byteBuf, n * 2)

                    // 更新 partial 显示（节流：每100ms最多更新一次）
                    if (!partial.isNullOrEmpty() && partial != lastPartial) {
                        lastPartial = partial
                        lastPartialText = partial
                        lastPartialChangeMs = SystemClock.elapsedRealtime()  // ★ 记录变化时间，不立即清静音
                        LogUtils.d("VoiceService", "识别中: '$partial' (RMS=${rms.toInt()}, 静音=$isSilence)")
                        val nowMs = SystemClock.elapsedRealtime()
                        if (nowMs - lastPartialUpdateMs >= 100) {
                            lastPartialUpdateMs = nowMs
                            withContext(Dispatchers.Main) {
                                FloatViewService.updateSubtitle("💬 $partial")
                            }
                        }
                    }

                    // 基于 RMS 的端点检测
                    val recordDuration = SystemClock.elapsedRealtime() - startMs

                    if (hasSpeechStarted) {
                        if (isSilence) {
                            // 连续静音帧计数
                            consecutiveSilenceFrames++
                            silenceDuration = consecutiveSilenceFrames * (n * 1000L / SpeechRecognizer.SAMPLE_RATE.toInt())

                            // VAD 诊断日志（每 500ms 一次）
                            if (recordDuration % 500 < 32) {
                                val sinceLastPartialChange = SystemClock.elapsedRealtime() - lastPartialChangeMs
                                LogUtils.d("VoiceService",
                                    "VAD诊断: duration=${recordDuration}ms, silence=${silenceDuration}ms, frames=${consecutiveSilenceFrames}, rms=${rms.toInt()}, 阈值=${adaptiveSilenceThreshold.toInt()}, partial静置=${sinceLastPartialChange}ms")
                            }

                            // 动态静音阈值：有结果 1200ms，无结果 800ms
                            val dynamicSilenceMs = if (lastPartial.isNotEmpty()) 1200L else 800L
                            // ★ VAD修复③（方案B）：结束还需 partial 稳定 800ms——
                            // sherpa partial 滞后于真实语音，识别器仍在出新字时不结束；
                            // 噪声吐字场景下 partial 终会停顿，800ms 无新字即可收尾，避免卡到 20s 超时
                            val sinceLastPartialChange = SystemClock.elapsedRealtime() - lastPartialChangeMs
                            if (silenceDuration >= dynamicSilenceMs
                                && recordDuration >= MIN_RECORD_MS
                                && sinceLastPartialChange >= 800L) {
                                LogUtils.d("VoiceService",
                                    "连续静音${silenceDuration}ms（${consecutiveSilenceFrames}帧），结束录音 (RMS=${rms.toInt()}, 阈值=${adaptiveSilenceThreshold.toInt()})")
                                sendRecognitionLog("⏹️ 结束录音 (静音${silenceDuration}ms, RMS=${rms.toInt()})")
                                shouldStopRecording.set(true)
                                // audioQueue.clear()  // 不清空队列，确保剩余帧也被处理和保存
                                break@loop
                            }
                        } else {
                            // 任何一帧非静音，重置连续静音计数
                            consecutiveSilenceFrames = 0
                            silenceDuration = 0
                        }

                        // ★ VAD修复④（2026-10-15）：识别文本稳定作为独立结束条件（与上方静音条件 OR）——
                        // 环境残留声原始 RMS 66~149 与新阈值 150 临界抖动时，静音计数反复清零、永远凑不齐 1216ms，
                        // 录音会拖到 20s 超时（实车日志"拜拜下一曲"等 3 次，partial 静置 5~12s 仍在录）。
                        // 识别器已出过字且 2s 不再出新字 = 用户说完了，即使残留声 RMS 高于静音阈值也收尾。
                        // 要求 lastPartial 非空：识别器从未出字（拾音弱/开口后无识别）时不能提前切，避免丢话。
                        if (lastPartial.isNotEmpty()
                            && recordDuration >= MIN_RECORD_MS
                            && SystemClock.elapsedRealtime() - lastPartialChangeMs >= PARTIAL_STABLE_END_MS) {
                            LogUtils.d("VoiceService",
                                "识别文本稳定${PARTIAL_STABLE_END_MS}ms（环境残留声高于静音阈值），结束录音 (RMS=${rms.toInt()}, 阈值=${adaptiveSilenceThreshold.toInt()})")
                            sendRecognitionLog("⏹️ 结束录音 (识别文本稳定${PARTIAL_STABLE_END_MS}ms)")
                            shouldStopRecording.set(true)
                            // audioQueue.clear()  // 不清空队列，确保剩余帧也被处理和保存
                            break@loop
                        }
                    }

                    // 超时保护
                    val timeoutLimit = if (hasSpeechStarted) MAX_RECORD_MS else WAIT_SPEECH_TIMEOUT_MS
                    if (recordDuration > timeoutLimit) {
                        LogUtils.d("VoiceService",
                            "录音超时（${if (hasSpeechStarted) "已开口" else "未检测到语音"}，${recordDuration}ms）")
                        shouldStopRecording.set(true)
                        // audioQueue.clear()  // 不清空队列，确保剩余帧也被处理和保存
                        break@loop
                    }
                }

                // 等待录音线程结束（最多等2秒，超时就 cancel，避免永久阻塞）
                shouldStopRecording.set(true)
                try {
                    // 主动 stop AudioRecord，中断阻塞的 read() 调用
                    try { record.stop() } catch (_: Exception) {}
                    // Job.join() 是无参的，用 withTimeoutOrNull 实现带超时的等待
                    withTimeoutOrNull(2000) { recordingJob.join() }
                } catch (_: Exception) {}
                if (recordingJob.isActive) {
                    recordingJob.cancel()
                }

                // 处理队列里剩余的音频帧（遇到连续静音就停止，避免长尾巴）
                var remainingSilenceFrames = 0
                var remainingProcessedFrames = 0
                while (true) {
                    // ★ 同上：队列最多积压 500 帧，销毁后继续 feed() 同样是"访问已释放识别器"
                    if (serviceDestroyed || !isActive) break
                    val frame = audioQueue.poll() ?: break
                    if (frame.length <= 0) break
                    val n = frame.length
                    System.arraycopy(frame.data, 0, shortBuf, 0, n)
                    recNoiseReducer.process(shortBuf, n, enableRnNoise = false)

                    // ★ 前5帧强制处理（保留约160ms余量），之后遇到连续3帧静音就停止
                    if (remainingProcessedFrames >= 5) {
                        val frameRms = SpeechRecognizer.calculateRms(shortBuf, n)
                        if (frameRms < adaptiveSilenceThreshold) {
                            remainingSilenceFrames++
                            if (remainingSilenceFrames >= 3) {
                                LogUtils.d("VoiceService", "处理剩余帧时遇到连续静音，停止（已处理${remainingProcessedFrames}帧，丢弃队列剩余${audioQueue.size}帧）")
                                break
                            }
                        } else {
                            remainingSilenceFrames = 0
                        }
                    }

                    // 应用增益（保存和识别都用加增益后的）
                    applyGain(shortBuf, n)
                    val baiduBytes = ByteArray(n * 2)
                    shortsToBytes(shortBuf, n, baiduBytes)
                    audioBuffer.write(baiduBytes)
                    shortsToBytes(shortBuf, n, byteBuf)
                    val remainingPartial = recognizer.feed(byteBuf, n * 2)
                    // ★ VAD修复③（隐患2）：剩余帧中识别器仍在出新字 = 语音未结束，
                    // 重置剩余静音计数，避免丢弃仍含有效语音的帧
                    if (!remainingPartial.isNullOrEmpty() && remainingPartial != lastPartial) {
                        lastPartial = remainingPartial
                        lastPartialText = remainingPartial
                        remainingSilenceFrames = 0
                    }
                    remainingProcessedFrames++
                }

                finalText = recognizer.finish()
                LogUtils.d("VoiceService", "sherpa-onnx 识别文本: '$finalText'")

                // 保存本次录音为 WAV 文件（调试开关 SAVE_RECORDINGS，默认关闭）
                if (SAVE_RECORDINGS) {
                    try {
                        val saveLabel = finalText.ifEmpty { "未识别" }
                        // ★ 保存的就是识别器实际收到的完整音频（和识别器完全一致）
                        AudioSaver.saveRecording(audioBuffer.toByteArray(), saveLabel)
                    } catch (e: Exception) {
                        LogUtils.w("VoiceService", "保存录音失败: ${e.message}")
                    }
                }

                LogUtils.d("VoiceService", "最终识别文本（sherpa-onnx离线）: '$finalText'")
            } finally {
                offlineRecognitionActive = false  // ★ 识别结束，允许下一次离线识别启动
                activeRecord = null
                activeRecognizer = null
                activeNoiseReducer = null
                // ★ P1：服务销毁时资源由 onDestroy 主线程统一释放（serviceDestroyed=true 时跳过），
                // 避免与 onDestroy 直接 release 造成双释放；正常结束路径仍在此释放。
                if (!serviceDestroyed) {
                    try { record.stop() } catch (_: Exception) {}
                    record.release()
                    recNoiseReducer.release()
                    try { recognizer.release() } catch (_: Exception) {}
                }
                withContext(Dispatchers.Main) {
                    // 只清理自己的 job，避免快速连续调用时误清新job
                    if (recognitionSessionId == mySessionId) {
                        recognitionJob = null
                    }
                }
            }
            withContext(Dispatchers.Main) { handleText(finalText) }
        } catch (e: Exception) {
            // ★ 初始化/运行段异常统一清理：任何路径都复位互斥标志 + 清 activeRecord + 恢复唤醒
            LogUtils.e("VoiceService", "离线识别异常: ${e.message}")
            offlineRecognitionActive = false
            activeRecord = null
            activeRecognizer = null
            activeNoiseReducer = null
            // ★ P1：服务销毁时由 onDestroy 统一释放
            if (!serviceDestroyed) {
                try { record.stop() } catch (_: Exception) {}
                try { record.release() } catch (_: Exception) {}
                try { recognizer.release() } catch (_: Exception) {}
            }
            withContext(Dispatchers.Main) { resumeWake() }
            return@launch
        }
        // ★ LAZY 启动：先完成赋值再 start，确保协程 finally 里
        // recognitionJob = null 不会与赋值竞态（修复：快速完成时误清新 job）
        // ★ P0 修复：start() 必须在协程体外（方法体内）调用——
        // LAZY 协程不自动执行，若 start() 在协程体内则循环依赖、协程永不启动
        }
        recognitionJob!!.start()
    }

    /**
     * 对 PCM 音频数据应用增益放大（识别阶段专用）
     * 使用独立的 asrGain（默认 8.0x，可在设置页调整，范围 5.0~10.0）。
     * 注意：当前默认 8.0 高于唤醒增益（默认 4.5x），
     * 若近场说话波形削顶失真、识别率下降，建议调低 asrGain。
     * 保存的 WAV 是增益后的音频（与喂给识别器的一致），回听音量偏大属正常。
     */
    private fun applyGain(buffer: ShortArray, length: Int) {
        val gain = WakeWordEngine.getAsrGain()
        if (gain <= 1.0f) return  // 增益为 1.0 时不需要处理
        for (i in 0 until length) {
            val amplified = buffer[i] * gain
            // 防止溢出，截断到 short 范围
            buffer[i] = when {
                amplified > Short.MAX_VALUE -> Short.MAX_VALUE
                amplified < Short.MIN_VALUE -> Short.MIN_VALUE
                else -> amplified.toInt().toShort()
            }
        }
    }

    // 网络相关逻辑已移到 NetworkMonitor

    // ---------- 文本处理 ----------
    /**
     * 同音字/常见识别错误纠正
     * 把语音识别中常见的同音字错误自动纠正为正确的词
     * 例如："牛围村" -> "牛圩村"（圩和围同音 wéi）
     */
    private fun correctHomophones(text: String): String {
        // 先去除空格（sherpa-onnx 识别结果中词之间有空格，如"导航 到 牛 为 春"）
        var result = text.replace(" ", "")
        // 同音字纠正映射表：识别错的词 -> 正确的词
        val corrections = mapOf(
            // 牛圩村的各种同音字/识别错误变体
            "牛围村" to "牛圩村",
            "牛为村" to "牛圩村",
            "牛韦村" to "牛圩村",
            "牛围春" to "牛圩村",
            "牛为春" to "牛圩村",
            "牛韦春" to "牛圩村",
            "牛围存" to "牛圩村",
            "牛为存" to "牛圩村",
            "牛韦存" to "牛圩村",
            // 其他常见同音字纠正
            "娅" to "亚",
            "米娅" to "米亚",
            // 空调控制："调"常被识别成"条"（发音相同 tiáo）
            "空调条到" to "空调调到",
            "空调条的" to "空调调到",  // "到"被识别成"的"的情况
            "条到" to "调到",
            "条至" to "调至",
            // 导航："导航到"常被 sherpa 识别成"导航道"（dao 同音），纠正后 dest 不再带"道"字
            "导航道" to "导航到",
            "到行道" to "导航到",  // "导航"→"到行"的更离谱变体
            "到行到" to "导航到",
            "到航道" to "导航到",  // 10-15 实车："导航到"→"到航道"（"到航道米亚发园"未匹配重录）
            "道行道" to "导航到",  // "导航"→"道行"变体
            "下一局" to "下一曲"   // "下一曲"→"下一局"（局/曲近音，10-08 实车"下一局"未匹配）
            // 可以在这里继续添加其他同音字纠正，例如：
            // "七里香" to "七里香",  // 如果识别成其他同音字
            // "万达广场" to "万达广场",
        )
        for ((wrong, correct) in corrections) {
            if (result.contains(wrong)) {
                result = result.replace(wrong, correct)
            }
        }
        return result
    }

    private fun handleText(text: String) {
        currentState = State.PROCESSING

        // 记录用户说的话到文件日志（方便用户在日志查看页面查看识别是否完整）
        LogUtils.i("VoiceService", "识别文本: '$text'")
        // 同音字/常见错误纠正：把识别错的词自动纠正
        val correctedText = correctHomophones(text)
        if (correctedText != text) {
            LogUtils.i("VoiceService", "同音字纠正: '$text' -> '$correctedText'")
        }
        lastRecognizedText = correctedText
        FloatViewService.updateSubtitle("👉 $correctedText")
        scheduleSubtitleClear(15000)

        // 发送广播，将识别文本显示到设置页的运行日志中（不管有没有匹配到意图）
        if (correctedText.isNotBlank()) {
            sendRecognitionLog("🎤 识别: $correctedText")
        }

        if (text.isBlank()) {
            // 没听清：恢复系统音量到原始值，TTS 播报时请求音频焦点，音乐自动降低
            // TTS结束后保持原始音量值，不降到0
            restoreMediaVolume()

            if (!hasSpeechStartedThisSession) {
                // 用户根本没开口（8秒超时）：直接退出到待机状态，不提示"没有听清"
                LogUtils.i("VoiceService", "唤醒后8秒未检测到有效语音，自动退出到待机状态")
                FloatViewService.updateSubtitle("")
                currentState = State.IDLE
                resumeWake()
                return
            }

            // 用户开口了但是没识别到内容（可能是噪音或说话太小）：提示"没有听清"，可以重试
            noSpeechRetryCount++
            LogUtils.w("VoiceService", "用户开口了但未识别到有效内容（第${noSpeechRetryCount}次）")

            if (noSpeechRetryCount >= MAX_NO_SPEECH_RETRY) {
                // 连续2次开口但没识别到，自动退出
                LogUtils.i("VoiceService", "连续${MAX_NO_SPEECH_RETRY}次未识别到有效内容，自动退出到待机状态")
                FloatViewService.updateSubtitle("")
                currentState = State.IDLE
                resumeWake()
                return
            }

            FloatViewService.updateSubtitle(getString(R.string.subtitle_not_heard))
            // ★ 如果本次是"在线失败回退离线"的场景，离线也没听清时直接恢复唤醒监听，不再重试
            // 防止无限循环：在线失败→回退离线→离线没听清→又startRecognition()→又选在线→又失败...
            if (isFallbackFromOnline) {
                LogUtils.d("VoiceService", "在线失败回退离线后仍未识别到内容，直接恢复唤醒监听（避免无限循环）")
                isFallbackFromOnline = false
                currentState = State.IDLE
                resumeWake()
                return
            }
            // 设置标志位：TTS说完后直接重新监听，不需要唤醒词（和没听懂分支一致，避免固定3秒延迟竞态）
            isRetryListening = true
            ttsEngine.speak(getString(R.string.tts_not_heard))
            if (!ttsEngine.isReady) {
                // TTS不可用时，直接重新监听
                isRetryListening = false
                LogUtils.d("VoiceService", "TTS不可用，直接重新开始录音识别")
                mainHandler.postDelayed({
                    startRecognition()
                }, 300)
            } else {
                // ★ 超时兜底：TTS播报后5秒内如果没收到 onSpeakDone 回调，自动恢复唤醒监听
                // 防止TTS引擎内部错误导致 onSpeakDone 不回调，服务卡在 PROCESSING 状态
                mainHandler.postDelayed({
                    if (isRetryListening) {
                        LogUtils.w("VoiceService", "TTS播报超时（5秒未收到onSpeakDone），自动恢复唤醒监听")
                        isRetryListening = false
                        currentState = State.IDLE
                        resumeWake()
                    }
                }, 5000)
            }
            return
        }

        val rawIntent = intentParser.parse(correctedText)
        // 导航意图的地名同音字纠正：如果是 nav.to，对 dest 参数做拼音模糊匹配
        val intent = if (rawIntent != null && rawIntent.action == "nav.to") {
            val dest = rawIntent.params["dest"]
            if (dest != null) {
                val matchedDest = placeMatcher.match(dest)
                if (matchedDest != null && matchedDest != dest) {
                    LogUtils.d("VoiceService", "地名匹配: '$dest' -> '$matchedDest'")
                    // 创建新的 VoiceIntent，替换 dest 参数
                    val newParams = rawIntent.params.toMutableMap()
                    newParams["dest"] = matchedDest
                    VoiceIntent(rawIntent.id, rawIntent.action, newParams)
                } else {
                    rawIntent
                }
            } else {
                rawIntent
            }
        } else {
            rawIntent
        }
        if (intent == null) {
            // 没听懂：恢复系统音量到原始值，TTS 播报时请求音频焦点，音乐自动降低
            // TTS结束后保持原始音量值，不降到0
            restoreMediaVolume()
            LogUtils.w("VoiceService", "未匹配到意图: '$correctedText'")
            // 发送广播，将没听懂的结果显示到设置页的运行日志中
            sendRecognitionLog("❌ 未匹配: $correctedText")
            FloatViewService.updateSubtitle(getString(R.string.subtitle_not_understood))
            // ★ 如果本次是"在线失败回退离线"的场景，离线也没听懂时直接恢复唤醒监听，不再重试
            // 防止无限循环：在线失败→回退离线→离线没听懂→又startRecognition()→又选在线→又失败...
            if (isFallbackFromOnline) {
                LogUtils.d("VoiceService", "在线失败回退离线后仍未匹配到意图，直接恢复唤醒监听（避免无限循环）")
                isFallbackFromOnline = false
                currentState = State.IDLE
                resumeWake()
                return
            }
            // 设置标志位：TTS说完后直接重新监听，不需要唤醒词
            isRetryListening = true
            ttsEngine.speak(getString(R.string.tts_not_understood))
            if (!ttsEngine.isReady) {
                // TTS不可用时，直接重新监听
                isRetryListening = false
                LogUtils.d("VoiceService", "TTS不可用，直接重新开始录音识别")
                mainHandler.postDelayed({
                    startRecognition()
                }, 300)
            }
            return
        }

        // 正常识别完成：恢复媒体音量到原始值，让 TTS 播报结果能听到
        restoreMediaVolume()
        // 成功识别，重置连续没说话的计数
        noSpeechRetryCount = 0
        LogUtils.i("VoiceService", "匹配意图: ${intent.action}, 参数: ${intent.params}")
        // 发送广播，将意图匹配结果显示到设置页的运行日志中
        sendRecognitionLog("✅ 匹配: ${intent.action} → ${intent.params}")
        if (intent.action == "app.cancel") {
            currentState = State.IDLE
            FloatViewService.updateSubtitle(getString(R.string.subtitle_cancelled))
            resumeWake()
            return
        }

        // 音乐搜索（已移除无障碍自动搜索，只打开播放器并提示手动搜索）
        if (intent.action == "media.search_play") {
            val result = skillExecutor.execute(intent)
            FloatViewService.updateSubtitle("✅ ${result.spoken}")
            ttsEngine.speak(result.spoken)
            if (!ttsEngine.isReady) {
                currentState = State.IDLE
                resumeWake()
            }
            return
        }

        // 天气查询（需要网络请求，在后台线程执行）
        if (intent.action == "ask.weather") {
            // 从意图参数中提取城市名（用户说"北京天气"时）
            // 支持"明天蚌埠天气"这种说法：提取"蚌埠"作为城市名
            val rawCity = intent.params["city"]
            val specifiedCity = when {
                rawCity.isNullOrBlank() -> null
                skillExecutor.isOnlyTimeWord(rawCity) -> null  // 只有时间词，没有城市名
                else -> skillExecutor.extractCity(rawCity)  // 去掉时间词，提取城市名
            }

            // 先播报"正在查询"，让用户知道正在处理
            val searchingText = if (!specifiedCity.isNullOrBlank()) {
                "正在查询${specifiedCity}天气，请稍候"
            } else {
                "正在查询当前位置天气，请稍候"
            }
            FloatViewService.updateSubtitle("🔍 $searchingText")
            ttsEngine.speak(searchingText)

            // 在后台协程执行网络请求
            // ★ 审计 #8 修复：裸 Thread{} 改为 scope.launch(Dispatchers.IO)——统一生命周期管理：
            // 服务销毁时 scope.cancel() 级联取消进行中的查询；线程池复用，避免每次 new Thread。
            scope.launch(Dispatchers.IO) {
                try {
                    // 从识别文本中提取时间词（今天/明天/后天）
                    val timeIndex = skillExecutor.getTimeIndex(correctedText)
                    val weatherResult = skillExecutor.queryWeather(specifiedCity, timeIndex)

                    if (weatherResult == null) {
                        // 定位失败：提示用户说城市名，引导用户重新说
                        LogUtils.w("VoiceService", "天气查询定位失败，提示用户说城市名")
                        mainHandler.post {
                            val guideText = "无法确定当前位置，您可以说北京天气、上海天气来查询指定城市的天气"
                            FloatViewService.updateSubtitle("📍 $guideText")
                            ttsEngine.speak(guideText)
                            // TTS说完后重新进入聆听状态，让用户说城市名
                            isRetryListening = true
                            if (!ttsEngine.isReady) {
                                isRetryListening = false
                                mainHandler.postDelayed({ startRecognition() }, 300)
                            }
                        }
                    } else {
                        // 查询成功：播报天气结果
                        LogUtils.i("VoiceService", "天气查询结果: $weatherResult")
                        mainHandler.post {
                            FloatViewService.updateSubtitle("🌤️ $weatherResult")
                            ttsEngine.speak(weatherResult)
                            lastIntentResult = "天气: $weatherResult"
                            if (!ttsEngine.isReady) {
                                currentState = State.IDLE
                                resumeWake()
                            }
                            // ★ 原"5 秒未收到 onSpeakDone 就强制恢复"的兜底已删除，原因有二：
                            //  1) 守卫只判 currentState != State.IDLE —— 用户 5 秒内再次唤醒时，
                            //     这个陈旧 runnable 会把新会话强行拉回 IDLE 并 resumeWake()；
                            //  2) TtsEngine 现在自带按 utterance 粒度的播报看门狗（不回调 onDone 时
                            //     主动释放音频焦点 + 回调 onSpeakDone），覆盖同一失效场景且不会
                            //     误伤长播报（时长按文本长度估算，而非固定 5 秒）。
                        }
                    }
                } catch (e: Exception) {
                    LogUtils.w("VoiceService", "天气查询异常: ${e.message}")
                    mainHandler.post {
                        val errorText = "天气查询失败，请检查网络连接"
                        FloatViewService.updateSubtitle("❌ $errorText")
                        ttsEngine.speak(errorText)
                        currentState = State.IDLE
                        resumeWake()
                    }
                }
            }
            return
        }

        // 油价查询（需要网络请求，在后台线程执行）
        if (intent.action == "ask.oil_price") {
            // 从意图参数中提取省份名（用户说"安徽油价"时）
            val rawProvince = intent.params["province"]
            val specifiedProvince = when {
                rawProvince.isNullOrBlank() -> null
                else -> skillExecutor.extractProvince(rawProvince)
            }

            // 先播报"正在查询"，让用户知道正在处理
            val searchingText = if (!specifiedProvince.isNullOrBlank()) {
                "正在查询${specifiedProvince}今日油价，请稍候"
            } else {
                "正在查询今日油价，请稍候"
            }
            FloatViewService.updateSubtitle("⛽ $searchingText")
            ttsEngine.speak(searchingText)

            // 在后台协程执行网络请求
            // ★ 审计 #8 修复：裸 Thread{} 改为 scope.launch(Dispatchers.IO)——统一生命周期管理。
            scope.launch(Dispatchers.IO) {
                try {
                    val oilResult = skillExecutor.queryOilPrice(specifiedProvince)
                    LogUtils.i("VoiceService", "油价查询结果: $oilResult")

                    mainHandler.post {
                        FloatViewService.updateSubtitle("⛽ $oilResult")
                        ttsEngine.speak(oilResult)
                        lastIntentResult = "油价: $oilResult"
                        if (!ttsEngine.isReady) {
                            currentState = State.IDLE
                            resumeWake()
                        }
                        // ★ 原"5 秒未收到 onSpeakDone 就强制恢复"的兜底已删除，原因同天气分支：
                        // 守卫过弱（只判 currentState != IDLE，会打断 5 秒内的新一轮会话），
                        // 且 TtsEngine 的播报看门狗已按 utterance 粒度覆盖该失效场景。
                    }
                } catch (e: Exception) {
                    LogUtils.w("VoiceService", "油价查询异常: ${e.message}")
                    mainHandler.post {
                        val errorText = "油价查询失败，请检查网络连接"
                        FloatViewService.updateSubtitle("❌ $errorText")
                        ttsEngine.speak(errorText)
                        currentState = State.IDLE
                        resumeWake()
                    }
                }
            }
            return
        }

        // ★ 导航意图特殊处理：先 TTS 播报，播报完再拉起导航
        // 原因：如果先拉起导航再 TTS 播报，导航的语音和我们的 TTS 会同时响，声音重叠
        if (intent.action == "nav.to" || intent.action == "nav.home" || intent.action == "nav.company" || intent.action == "nav.nearby") {
            val spoken = when (intent.action) {
                "nav.home" -> "正在为您导航回家"
                "nav.company" -> "正在为您导航去公司"
                "nav.nearby" -> {
                    val keyword = intent.params["keyword"] ?: ""
                    if (keyword.isNotBlank()) "正在为您搜索附近的$keyword" else "正在为您搜索附近"
                }
                else -> {
                    val dest = intent.params["dest"] ?: ""
                    if (dest.isNotBlank()) "正在为您导航到$dest" else "正在为您导航"
                }
            }
            LogUtils.i("VoiceService", "导航意图：先 TTS 播报'$spoken'，播报完再拉起导航（避免声音重叠）")
            pendingNavIntent = intent
            FloatViewService.updateSubtitle("🧭 $spoken")
            ttsEngine.speak(spoken)
            if (!ttsEngine.isReady) {
                // TTS 不可用，直接拉起高德
                LogUtils.w("VoiceService", "TTS 不可用，直接拉起高德")
                pendingNavIntent?.let { navIntent ->
                    skillExecutor.execute(navIntent)
                    pendingNavIntent = null
                }
                currentState = State.IDLE
                resumeWake()
            }
            return
        }

        val result = skillExecutor.execute(intent)
        LogUtils.i("VoiceService", "执行结果: handled=${result.handled}, spoken='${result.spoken}'")
        lastIntentResult = if (result.handled) getString(R.string.result_executed, result.spoken) else getString(R.string.result_unmatched, result.spoken)
        FloatViewService.updateSubtitle("✅ ${result.spoken}")

        if (result.spoken.isBlank()) {
            currentState = State.IDLE
            resumeWake()
            return
        }

        // 如果拉起了支持语音选择的导航，标记待暂停（TTS播完后再暂停，避免TTS播报时麦克风已释放）
        if (result.needsMicPause) {
            pendingExternalNavPause = true
            LogUtils.i("VoiceService", "导航应用支持语音选择，TTS播完后将暂停唤醒监听给导航让麦")
        }

        ttsEngine.speak(result.spoken)
        if (!ttsEngine.isReady) {
            currentState = State.IDLE
            if (pendingExternalNavPause) {
                pendingExternalNavPause = false
                pauseWakeForExternalNav()
            } else {
                resumeWake()
            }
        }
    }


    /**
     * 记录识别日志到文件（日志查看页面可以查看和导出）
     */
    private fun sendRecognitionLog(message: String) {
        LogUtils.i("Recognition", message)
    }


    override fun onDestroy() {
        instance = null
        currentState = State.IDLE
        // ★ 修复：服务销毁时无条件恢复音频流音量。识别阶段会把 MUSIC/ALARM/SYSTEM/NOTIFICATION
        // 四路流置 0（AudioFocusManager.muteMediaVolume），而原先只有 ACTION_STOP 分支会恢复；
        // 服务被系统回收/低内存杀死（不走 ACTION_STOP）时四路音量会永久停在 0，只能手动调回。
        restoreMediaVolume()
        // ★ P1（审计 v6 追加）：不再 runBlocking 等待识别协程（主线程阻塞 ≤1.5s 有 ANR 风险，车机 CPU 慢时更甚）。
        // 释放流程改为：先置 serviceDestroyed（协程 finally/catch 检测后跳过资源释放），再 scope.cancel()，
        // 然后主线程直接 stop/release 活动资源（record/recognizer/noiseReducer），协程在 IO 线程自行退出。
        // 死锁问题随之消失：不再有主线程等待 join，也就没有与协程 withContext(Main) 的互相等待。
        serviceDestroyed = true
        scope.cancel()
        // ★ 主动中断阻塞中的 record.read() 并通知录音线程退出：
        // read(READ_BLOCKING) 不响应协程取消，若不 stop，录音协程会一直空转 sleep 循环
        shouldStopRecording.set(true)
        try { activeRecord?.stop() } catch (_: Exception) {}
        // ★ P1：主线程直接释放识别资源（协程 finally 已因 serviceDestroyed 跳过，不会双 release）
        try { activeRecord?.release() } catch (_: Exception) {}
        try { activeRecognizer?.release() } catch (_: Exception) {}
        try { activeNoiseReducer?.release() } catch (_: Exception) {}
        activeRecord = null
        activeRecognizer = null
        activeNoiseReducer = null
        // 注意顺序：先停止唤醒线程（会等待线程结束），再关闭 ONNX session
        // 防止线程还在访问已关闭的 session 导致崩溃
        stopWakeListening()
        wakeWordEngine.close()
        // 释放缓存的 sherpa-onnx Model，避免一直占内存（小模型约120MB，大模型可能1.5GB）
        SpeechRecognizer.releaseCachedModel()
        // 注销电话状态监听
        phoneStateMonitor.stop()
        // 注销网络变化监听
        networkMonitor.stop()
        // 注销车机唤醒广播接收器
        unregisterCarWakeupReceiver()
        // 释放百度语音识别引擎（EventManager + factory），避免服务反复启停时 SDK 资源累积泄漏
        // 注意：只释放引擎，保留配置（appId/apiKey/secretKey），下次 init() 直接复用
        baiduAsrManager.releaseEngine()
        // 取消 MediaSkill 待执行的自动播放延迟任务（服务销毁后不应再发媒体按键）
        skillExecutor.cancelPendingTasks()
        ttsEngine.shutdown()
        // 释放提示音播放器
        toneGenerator?.release()
        toneGenerator = null
        FloatViewService.updateSubtitle("")
        mainHandler.removeCallbacks(clearSubtitleRunnable)
        // 取消外部导航暂停定时器
        externalNavPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        externalNavPauseRunnable = null
        // 取消待执行的唤醒监听重试
        mainHandler.removeCallbacks(wakeRestartRunnable)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleSubtitleClear(delayMs: Long) {
        mainHandler.removeCallbacks(clearSubtitleRunnable)
        mainHandler.postDelayed(clearSubtitleRunnable, delayMs)
    }

    private val clearSubtitleRunnable = Runnable {
        FloatViewService.updateSubtitle("")
    }

    private fun shortsToBytes(shortData: ShortArray, count: Int, out: ByteArray) {
        for (i in 0 until count) {
            val s = shortData[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
    }

    // ============================================================
    // 车机唤醒广播接收器相关方法
    // ============================================================

    /**
     * 注册车机唤醒广播接收器
     * 动态注册不受 Android 8.0+ 静态广播黑名单限制
     * 熄火点火时，蓝牙等系统应用会发送这些广播，我们收到后拉起 App
     */
    private fun registerCarWakeupReceiver() {
        if (carWakeupReceiver != null) {
            LogUtils.w("VoiceService", "车机唤醒广播接收器已注册，跳过")
            return
        }

        carWakeupReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                val action = intent?.action ?: return
                LogUtils.i("VoiceService", "收到车机唤醒广播: $action")

                // 只启动服务，不启动 Activity（Android 10+ 禁止后台启动 Activity）
                // 服务启动后会自己判断是否需要拉起主界面
                if (!isRunning) {
                    LogUtils.i("VoiceService", "服务未运行，通过唤醒广播启动服务")
                    try {
                        // ★ onReceive 的 this 是 BroadcastReceiver（非 Service），
                        // 动态注册时 context 参数就是 Service 实例本身，用它启动服务
                        val serviceIntent = android.content.Intent(context, VoiceAssistantService::class.java)
                        serviceIntent.action = ACTION_START
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            context?.startForegroundService(serviceIntent)
                        } else {
                            context?.startService(serviceIntent)
                        }
                    } catch (e: Exception) {
                        LogUtils.e("VoiceService", "唤醒广播启动服务失败: ${e.message}")
                    }
                }
            }
        }

        val filter = android.content.IntentFilter().apply {
            WAKEUP_ACTIONS.forEach { addAction(it) }
            priority = android.content.IntentFilter.SYSTEM_HIGH_PRIORITY
        }

        try {
            registerReceiver(carWakeupReceiver, filter)
            LogUtils.i("VoiceService", "车机唤醒广播接收器注册成功，共 ${WAKEUP_ACTIONS.size} 个 Action")
        } catch (e: Exception) {
            LogUtils.e("VoiceService", "注册车机唤醒广播接收器失败: ${e.message}")
            carWakeupReceiver = null
        }
    }

    /**
     * 注销车机唤醒广播接收器
     */
    private fun unregisterCarWakeupReceiver() {
        carWakeupReceiver?.let { receiver ->
            try {
                unregisterReceiver(receiver)
                LogUtils.i("VoiceService", "车机唤醒广播接收器已注销")
            } catch (e: Exception) {
                LogUtils.w("VoiceService", "注销车机唤醒广播接收器失败: ${e.message}")
            }
        }
        carWakeupReceiver = null
    }
}

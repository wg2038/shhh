package io.github.wg2038.shhh

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Foreground service that bridges Android sensors, wake locks, and Do Not Disturb
 * policy APIs to [FlipStateMachine] and [StillnessDetector].
 */
class ShhhService : Service(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private lateinit var notifManager: NotificationManager
    private lateinit var powerManager: PowerManager
    private lateinit var audioManager: AudioManager
    private var vibrator: Vibrator? = null
    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var prefs: SharedPreferences

    private lateinit var sensorThread: HandlerThread
    private lateinit var sensorHandler: Handler

    private var gravitySensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private var gyroscopeSensor: Sensor? = null
    private var proximitySensor: Sensor? = null
    private var significantMotionSensor: Sensor? = null
    private var activeOrientationSensor: Sensor? = null
    private var hasOpticalProximity: Boolean = false

    private lateinit var stillnessDetector: StillnessDetector
    private lateinit var flipStateMachine: FlipStateMachine
    private val accelTimestampNormalizer = SensorTimestampNormalizer(MAX_CLOCK_SKEW_MS)
    private val gyroTimestampNormalizer = SensorTimestampNormalizer(MAX_CLOCK_SKEW_MS)

    private var currentXValue: Float = 0f
    private var currentYValue: Float = 0f
    private var currentZValue: Float = 0f

    private var isProximityNear: Boolean = false
    private var hasOrientationSample: Boolean = false
    private var lastOrientationTimestampMs: Long = -1L
    private var hasProximitySample: Boolean = false
    private var consecutiveGyroDisturbances: Int = 0

    @Volatile
    private var wasDndActivatedByService: Boolean = false

    @Volatile
    private var lastStartId: Int = 0

    private val lifecycleLock = Any()

    private enum class SensorMode {
        STOPPED,
        IDLE_LISTENING,
        FAST_SAMPLING,
        FLIPPED_LOW_POWER,
        EXIT_VALIDATION,
    }

    @Volatile
    private var sensorMode = SensorMode.STOPPED
    private var exitValidationActive = false
    private var pendingAutoLock = false

    private var registeredOrientationRate: Int? = null
    private var registeredOrientationLatency: Int? = null
    private var registeredFastAccel = false
    private var registeredFastGyro = false
    private var registeredProximity = false
    private var registeredSignificantMotion = false

    private val sensorLock = Any()
    private val dndLock = Any()

    @Volatile
    private var shuttingDown = false

    private val significantMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            if (shuttingDown || !this@ShhhService::sensorHandler.isInitialized) return
            sensorHandler.post {
                if (shuttingDown || activeInstance !== this@ShhhService || !this@ShhhService::flipStateMachine.isInitialized) {
                    return@post
                }
                synchronized(sensorLock) {
                    registeredSignificantMotion = false
                }
                if (flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED &&
                    sensorMode == SensorMode.FLIPPED_LOW_POWER
                ) {
                    onLiftSignal()
                }
            }
        }
    }

    private val returnToLowPowerRunnable: Runnable = Runnable {
        if (!this::flipStateMachine.isInitialized || shuttingDown || activeInstance !== this) return@Runnable
        if (flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED) {
            if (flipStateMachine.pendingTarget == FlipStateMachine.Target.NONE) {
                exitValidationActive = false
                applySensorMode(SensorMode.FLIPPED_LOW_POWER)
                if (!pendingAutoLock) releaseWakeLock()
            } else {
                sensorHandler.postDelayed(returnToLowPowerRunnable, 500L)
            }
        } else {
            exitValidationActive = false
            if (!pendingAutoLock) releaseWakeLock()
        }
    }

    private val autoLockRunnable = Runnable {
        pendingAutoLock = false
        try {
            if (!shuttingDown &&
                activeInstance === this &&
                this::flipStateMachine.isInitialized &&
                flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED &&
                flipStateMachine.pendingTarget == FlipStateMachine.Target.NONE &&
                _isFlippedDown.value &&
                powerManager.isInteractive
            ) {
                ShhhLockAccessibilityService.performLock()
            }
        } finally {
            if (!shuttingDown &&
                activeInstance === this &&
                this::flipStateMachine.isInitialized &&
                flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED &&
                flipStateMachine.pendingTarget == FlipStateMachine.Target.NONE &&
                !exitValidationActive
            ) {
                releaseWakeLock()
            }
        }
    }

    private val debounceRunnable = Runnable {
        if (!this::flipStateMachine.isInitialized || shuttingDown || activeInstance !== this) return@Runnable
        val now = SystemClock.elapsedRealtime()
        val stillness = if (flipStateMachine.phase == FlipStateMachine.Phase.DOWN_PENDING) {
            stillnessDetector.result(now)
        } else {
            null
        }
        applyDecision(flipStateMachine.onTimer(now, stillness))
    }

    private val orientationRetryRunnable = Runnable {
        if (!this::flipStateMachine.isInitialized || shuttingDown || activeInstance !== this) return@Runnable
        val mode = sensorMode
        if (mode != SensorMode.STOPPED && activeOrientationSensor != null) {
            applySensorMode(mode)
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock(timeoutMs: Long = 3_000L) {
        if (shuttingDown) return
        try {
            wakeLock?.acquire(timeoutMs.coerceAtLeast(1L))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire wake lock", e)
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release wake lock", e)
        }
    }

    private fun isInActiveCall(): Boolean {
        return try {
            val mode = audioManager.mode
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Exception) {
            false
        }
    }

    private val dndReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (shuttingDown) return
            val action = intent?.action ?: return
            if (action != NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED &&
                action != NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED
            ) {
                return
            }

            if (!notifManager.isNotificationPolicyAccessGranted) {
                sensorHandler.post {
                    if (shuttingDown || activeInstance !== this@ShhhService || !this@ShhhService::flipStateMachine.isInitialized) {
                        return@post
                    }
                    stopServiceDueToMissingDndPermission()
                }
                return
            }

            if (action != NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) {
                return
            }

            val currentFilter = notifManager.currentInterruptionFilter
            if (currentFilter == NotificationManager.INTERRUPTION_FILTER_ALL && _isDndActive.value) {
                sensorHandler.post {
                    if (shuttingDown ||
                        activeInstance !== this@ShhhService ||
                        !this@ShhhService::flipStateMachine.isInitialized ||
                        !_isDndActive.value ||
                        notifManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                    ) {
                        return@post
                    }
                    synchronized(dndLock) {
                        _isDndActive.value = false
                        _isFlippedDown.value = false
                        wasDndActivatedByService = false
                        persistState(active = false)
                    }
                    exitValidationActive = false
                    pendingAutoLock = false
                    updateNotification(active = false)
                    applyDecision(flipStateMachine.onExternalDndDisabled())
                }
            }
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (shuttingDown || intent?.action != Intent.ACTION_SCREEN_ON) return
            sensorHandler.post {
                if (shuttingDown || !this@ShhhService::flipStateMachine.isInitialized) return@post
                if (flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED &&
                    sensorMode != SensorMode.EXIT_VALIDATION
                ) {
                    onLiftSignal()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannel()
        updateNotification(active = _isDndActive.value)
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shhh:DebounceWakeLock").apply {
            setReferenceCounted(false)
        }
        vibrator = (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        prefs = getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_PRIVATE)

        sensorThread = HandlerThread("shhh-sensors").apply { start() }
        sensorHandler = Handler(sensorThread.looper)

        val dndFilter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_ACCESS_GRANTED_CHANGED)
        }
        registerReceiver(dndReceiver, dndFilter, Context.RECEIVER_NOT_EXPORTED)

        val screenFilter = IntentFilter(Intent.ACTION_SCREEN_ON)
        registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)

        gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY, false)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY, true)
        accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, false)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
        gyroscopeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE, false)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE, true)
        proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY, false)
        significantMotionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        activeOrientationSensor = gravitySensor ?: accelerometerSensor

        hasOpticalProximity = proximitySensor?.let {
            SensorClassifier.isHardwareOpticalProximity(it.name, it.vendor)
        } ?: false

        stillnessDetector = StillnessDetector(
            hasGyroscope = gyroscopeSensor != null,
            hasAccelerometer = accelerometerSensor != null,
        )
        flipStateMachine = FlipStateMachine(
            hasGyroscope = gyroscopeSensor != null,
            hasOpticalProximity = hasOpticalProximity,
        )

        synchronized(lifecycleLock) {
            activeInstance = this
        }

        if (prefs.getBoolean(PrefsKeys.KEY_DND_ACTIVE, false)) {
            val systemDndStillOn = notifManager.isNotificationPolicyAccessGranted &&
                notifManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
            if (systemDndStillOn) {
                wasDndActivatedByService = prefs.getBoolean(PrefsKeys.KEY_WAS_DND_ACTIVATED_BY_SERVICE, false)
                _isDndActive.value = true
                _isFlippedDown.value = true
            } else {
                persistState(active = false)
            }
        }

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        startForeground(NOTIFICATION_ID, buildNotification(active = _isDndActive.value), fgsType)

        synchronized(lifecycleLock) {
            activeInstance = this
            lastStartId = startId
            if (!notifManager.isNotificationPolicyAccessGranted) {
                _isRunning.value = false
                stopSelf(startId)
                return START_NOT_STICKY
            }

            if (!_isRunning.value || sensorMode == SensorMode.STOPPED) {
                _isRunning.value = true
                sensorHandler.removeCallbacksAndMessages(null)
                sensorHandler.post { startDetection() }
            }
        }
        return START_STICKY
    }

    private fun startDetection() {
        hasOrientationSample = false
        lastOrientationTimestampMs = -1L
        hasProximitySample = false
        isProximityNear = false
        consecutiveGyroDisturbances = 0
        exitValidationActive = false
        pendingAutoLock = false
        currentXValue = 0f
        currentYValue = 0f
        currentZValue = 0f
        accelTimestampNormalizer.reset()
        gyroTimestampNormalizer.reset()
        stillnessDetector.reset()
        flipStateMachine.reset(startFlipped = _isFlippedDown.value)
        sensorHandler.removeCallbacks(orientationRetryRunnable)
        releaseWakeLock()
        val initialMode = if (flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED) {
            SensorMode.FLIPPED_LOW_POWER
        } else {
            SensorMode.IDLE_LISTENING
        }
        applySensorMode(initialMode, force = true)
    }

    override fun onDestroy() {
        shuttingDown = true
        val wasActiveInstance = synchronized(lifecycleLock) {
            val isCurrent = activeInstance === this
            if (isCurrent) {
                activeInstance = null
                _isRunning.value = false
            }
            isCurrent
        }

        try {
            unregisterReceiver(dndReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {}

        if (this::sensorManager.isInitialized) {
            synchronized(sensorLock) {
                sensorManager.unregisterListener(this)
                if (registeredSignificantMotion) {
                    significantMotionSensor?.let {
                        sensorManager.cancelTriggerSensor(significantMotionListener, it)
                    }
                }
                clearRegisteredSensorFlags()
            }
        }
        if (this::sensorHandler.isInitialized) {
            sensorHandler.removeCallbacksAndMessages(null)
        }
        if (this::sensorThread.isInitialized) {
            sensorThread.quitSafely()
            try {
                sensorThread.join(1_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        if (wasActiveInstance) {
            restoreDndIfNeeded()
            _isRunning.value = false
            _isFlippedDown.value = false
            _isDndActive.value = false
        }
        sensorMode = SensorMode.STOPPED
        exitValidationActive = false
        pendingAutoLock = false
        releaseWakeLock()
        wakeLock = null
        hasOrientationSample = false
        lastOrientationTimestampMs = -1L
        hasProximitySample = false
        consecutiveGyroDisturbances = 0
        super.onDestroy()
    }

    private fun clearRegisteredSensorFlags() {
        registeredOrientationRate = null
        registeredOrientationLatency = null
        registeredFastAccel = false
        registeredFastGyro = false
        registeredProximity = false
        registeredSignificantMotion = false
    }

    private fun applySensorMode(mode: SensorMode, force: Boolean = false) {
        synchronized(sensorLock) {
            if (shuttingDown && mode != SensorMode.STOPPED) return
            if (!force &&
                sensorMode == mode &&
                (activeOrientationSensor == null || registeredOrientationRate != null)
            ) {
                return
            }
            sensorMode = mode

            if (force || mode == SensorMode.STOPPED) {
                sensorManager.unregisterListener(this)
                if (registeredSignificantMotion) {
                    significantMotionSensor?.let {
                        sensorManager.cancelTriggerSensor(significantMotionListener, it)
                    }
                }
                clearRegisteredSensorFlags()
                if (mode == SensorMode.STOPPED || mode == SensorMode.IDLE_LISTENING) {
                    hasProximitySample = false
                    isProximityNear = false
                }
                if (mode == SensorMode.STOPPED) {
                    sensorHandler.removeCallbacks(orientationRetryRunnable)
                    return
                }
            }

            val wantOrientationRate: Int
            val wantOrientationLatency: Int
            val wantFastAccel: Boolean
            val wantFastGyro: Boolean
            val wantProximity: Boolean
            val wantSignificantMotion: Boolean

            when (mode) {
                SensorMode.STOPPED -> return

                SensorMode.IDLE_LISTENING -> {
                    wantOrientationRate = SensorManager.SENSOR_DELAY_UI
                    wantOrientationLatency = IDLE_BATCH_LATENCY_US
                    wantFastAccel = false
                    wantFastGyro = false
                    wantProximity = false
                    wantSignificantMotion = false
                }

                SensorMode.FAST_SAMPLING -> {
                    wantOrientationRate = SensorManager.SENSOR_DELAY_GAME
                    wantOrientationLatency = 0
                    wantFastAccel = accelerometerSensor != null &&
                        accelerometerSensor?.type != activeOrientationSensor?.type
                    wantFastGyro = gyroscopeSensor != null
                    wantProximity = hasOpticalProximity
                    wantSignificantMotion = false
                }

                SensorMode.FLIPPED_LOW_POWER -> {
                    wantOrientationRate = SensorManager.SENSOR_DELAY_UI
                    wantOrientationLatency = IDLE_BATCH_LATENCY_US
                    wantFastAccel = false
                    wantFastGyro = false
                    wantProximity = hasOpticalProximity
                    wantSignificantMotion = significantMotionSensor != null
                }

                SensorMode.EXIT_VALIDATION -> {
                    wantOrientationRate = SensorManager.SENSOR_DELAY_UI
                    wantOrientationLatency = 0
                    wantFastAccel = false
                    wantFastGyro = false
                    wantProximity = hasOpticalProximity
                    wantSignificantMotion = false
                }
            }

            if (registeredFastAccel && !wantFastAccel) {
                accelerometerSensor?.let { sensorManager.unregisterListener(this, it) }
                registeredFastAccel = false
            }
            if (registeredFastGyro && !wantFastGyro) {
                gyroscopeSensor?.let { sensorManager.unregisterListener(this, it) }
                registeredFastGyro = false
            }
            if (registeredProximity && !wantProximity) {
                proximitySensor?.let { sensorManager.unregisterListener(this, it) }
                registeredProximity = false
                hasProximitySample = false
                isProximityNear = false
            }
            if (registeredSignificantMotion && !wantSignificantMotion) {
                significantMotionSensor?.let { sensorManager.cancelTriggerSensor(significantMotionListener, it) }
                registeredSignificantMotion = false
            }

            if (registeredOrientationRate != wantOrientationRate ||
                registeredOrientationLatency != wantOrientationLatency
            ) {
                activeOrientationSensor?.let { sensor ->
                    if (registeredOrientationRate != null) {
                        sensorManager.unregisterListener(this, sensor)
                    }
                    val registered = registerOrientationWithFallback(
                        sensor,
                        wantOrientationRate,
                        wantOrientationLatency,
                    )
                    if (registered) {
                        registeredOrientationRate = wantOrientationRate
                        registeredOrientationLatency = wantOrientationLatency
                        sensorHandler.removeCallbacks(orientationRetryRunnable)
                    } else {
                        registeredOrientationRate = null
                        registeredOrientationLatency = null
                        Log.w(TAG, "Failed to register orientation sensor listener; scheduling retry.")
                        if (!shuttingDown && activeInstance === this) {
                            sensorHandler.removeCallbacks(orientationRetryRunnable)
                            sensorHandler.postDelayed(orientationRetryRunnable, ORIENTATION_RETRY_DELAY_MS)
                        }
                    }
                }
            }

            if (!registeredFastAccel && wantFastAccel &&
                accelerometerSensor?.type != activeOrientationSensor?.type
            ) {
                accelerometerSensor?.let { accel ->
                    registeredFastAccel = registerSensorWithFallback(accel, SensorManager.SENSOR_DELAY_GAME, 0)
                    if (!registeredFastAccel) {
                        Log.w(TAG, "Failed to register fast accelerometer listener; falling back to no-accel stillness.")
                        val now = SystemClock.elapsedRealtime()
                        accelerometerSensor = null
                        accelTimestampNormalizer.reset()
                        stillnessDetector = StillnessDetector(
                            hasGyroscope = gyroscopeSensor != null,
                            hasAccelerometer = false,
                        )
                        stillnessDetector.reset(now)
                    }
                }
            }
            if (!registeredFastGyro && wantFastGyro) {
                gyroscopeSensor?.let { gyro ->
                    registeredFastGyro = registerSensorWithFallback(gyro, SensorManager.SENSOR_DELAY_GAME, 0)
                    if (!registeredFastGyro) {
                        Log.w(TAG, "Failed to register gyroscope listener; falling back to accel-only stillness.")
                        val now = SystemClock.elapsedRealtime()
                        gyroscopeSensor = null
                        gyroTimestampNormalizer.reset()
                        stillnessDetector = StillnessDetector(
                            hasGyroscope = false,
                            hasAccelerometer = accelerometerSensor != null,
                        )
                        stillnessDetector.reset(now)
                        flipStateMachine.disableGyroscope(now)?.let { newDeadline ->
                            val delay = (newDeadline - now).coerceAtLeast(0L)
                            acquireWakeLock(delay + FlipStateMachine.WAKE_LOCK_MARGIN_MS)
                            sensorHandler.removeCallbacks(debounceRunnable)
                            sensorHandler.postDelayed(debounceRunnable, delay)
                        }
                    }
                }
            }
            if (!registeredProximity && wantProximity) {
                proximitySensor?.let { prox ->
                    hasProximitySample = false
                    isProximityNear = false
                    registeredProximity = registerSensorWithFallback(prox, SensorManager.SENSOR_DELAY_NORMAL, 0)
                }
            }
            if (!registeredSignificantMotion && wantSignificantMotion) {
                significantMotionSensor?.let { sig ->
                    registeredSignificantMotion = sensorManager.requestTriggerSensor(significantMotionListener, sig)
                }
            }
        }
    }

    private fun registerSensorWithFallback(
        sensor: Sensor,
        samplingPeriodUs: Int,
        maxReportLatencyUs: Int,
    ): Boolean {
        val registered = sensorManager.registerListener(
            this,
            sensor,
            samplingPeriodUs,
            maxReportLatencyUs,
            sensorHandler,
        )
        if (registered) return true
        return sensorManager.registerListener(this, sensor, samplingPeriodUs, sensorHandler)
    }

    private fun registerOrientationWithFallback(
        sensor: Sensor,
        samplingPeriodUs: Int,
        maxReportLatencyUs: Int,
    ): Boolean {
        if (registerSensorWithFallback(sensor, samplingPeriodUs, maxReportLatencyUs)) return true
        if (sensor.type == Sensor.TYPE_GRAVITY) {
            val fallback = accelerometerSensor?.takeIf { it.type == Sensor.TYPE_ACCELEROMETER }
            if (fallback != null) {
                Log.w(TAG, "Gravity sensor registration failed; falling back to accelerometer for orientation.")
                activeOrientationSensor = fallback
                if (registerSensorWithFallback(fallback, samplingPeriodUs, maxReportLatencyUs)) return true
            }
        }
        return false
    }

    private fun onLiftSignal() {
        if (!this::flipStateMachine.isInitialized || shuttingDown) return
        if (flipStateMachine.phase != FlipStateMachine.Phase.FLIPPED) return
        exitValidationActive = true
        acquireWakeLock(EXIT_VALIDATION_TIMEOUT_MS + 500L)
        sensorHandler.removeCallbacks(returnToLowPowerRunnable)
        if (sensorMode != SensorMode.EXIT_VALIDATION) {
            applySensorMode(SensorMode.EXIT_VALIDATION)
        }
        sensorHandler.postDelayed(returnToLowPowerRunnable, EXIT_VALIDATION_TIMEOUT_MS)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (shuttingDown || activeInstance !== this || sensorMode == SensorMode.STOPPED) return
        val now = SystemClock.elapsedRealtime()

        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                if (event.values.isEmpty()) return
                val distance = event.values[0]
                if (!distance.isFinite()) return
                val maxRange = proximitySensor?.maximumRange?.takeIf { it > 0f } ?: 5.0f
                hasProximitySample = true
                isProximityNear = if (maxRange <= 4.0f) distance < maxRange else distance <= 4.0f

                if (hasOpticalProximity && !isProximityNear &&
                    flipStateMachine.phase == FlipStateMachine.Phase.FLIPPED
                ) {
                    onLiftSignal()
                }
                updateDetection(now)
            }

            Sensor.TYPE_GYROSCOPE -> {
                if (event.values.size < 3) return
                val sampleTimeMs = gyroTimestampNormalizer.normalize(event.timestamp, now)
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) {
                    consecutiveGyroDisturbances = 0
                    return
                }

                if (flipStateMachine.phase == FlipStateMachine.Phase.DOWN_PENDING &&
                    stillnessDetector.isWarmedUp(sampleTimeMs)
                ) {
                    val magnitude = sqrt(gx * gx + gy * gy + gz * gz)
                    if (magnitude > MAX_GYRO_DISTURBANCE) {
                        consecutiveGyroDisturbances++
                        if (consecutiveGyroDisturbances >= REQUIRED_DISTURBANCE_SAMPLES) {
                            consecutiveGyroDisturbances = 0
                            flipStateMachine.onMotionDisturbance(now)?.let { applyDecision(it) }
                        }
                    } else {
                        consecutiveGyroDisturbances = 0
                    }
                } else {
                    consecutiveGyroDisturbances = 0
                }
                stillnessDetector.addGyroscope(gx, gy, gz, sampleTimeMs)
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (event.values.size < 3) return
                val sampleTimeMs = accelTimestampNormalizer.normalize(event.timestamp, now)
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                stillnessDetector.addAccelerometer(ax, ay, az, sampleTimeMs)
                if (activeOrientationSensor?.type == Sensor.TYPE_ACCELEROMETER) {
                    updateOrientation(ax, ay, az, now)
                }
            }

            Sensor.TYPE_GRAVITY -> {
                if (event.values.size < 3) return
                if (activeOrientationSensor?.type == Sensor.TYPE_GRAVITY) {
                    updateOrientation(event.values[0], event.values[1], event.values[2], now)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun updateOrientation(x: Float, y: Float, z: Float, now: Long) {
        hasOrientationSample = true
        lastOrientationTimestampMs = now
        currentXValue = x
        currentYValue = y
        currentZValue = z
        updateDetection(now)
    }

    private fun updateDetection(now: Long) {
        if (isInActiveCall()) {
            if (flipStateMachine.phase == FlipStateMachine.Phase.DOWN_PENDING) {
                flipStateMachine.onCallActive()?.let { applyDecision(it) }
                return
            }
            if (flipStateMachine.phase == FlipStateMachine.Phase.IDLE) {
                return
            }
        }
        applyDecision(flipStateMachine.onObservation(buildObservation(now)))
    }

    private fun buildObservation(now: Long): FlipStateMachine.Observation {
        val hMag = sqrt(currentXValue * currentXValue + currentYValue * currentYValue)
        val proximity = when {
            !hasOpticalProximity -> FlipStateMachine.Proximity.NoOpticalSensor
            !hasProximitySample -> FlipStateMachine.Proximity.AwaitingFirstSample
            isProximityNear -> FlipStateMachine.Proximity.Near
            else -> FlipStateMachine.Proximity.Far
        }
        val orientationFresh = hasOrientationSample &&
            lastOrientationTimestampMs >= 0L &&
            now - lastOrientationTimestampMs <= ORIENTATION_SAMPLE_MAX_AGE_MS
        return FlipStateMachine.Observation(
            timestampMs = now,
            hasOrientationSample = orientationFresh,
            gravityZ = currentZValue,
            horizontalGravity = hMag,
            proximity = proximity,
        )
    }

    private fun applyDecision(decision: FlipStateMachine.Decision) {
        if (shuttingDown || activeInstance !== this) return
        val now = SystemClock.elapsedRealtime()

        if (decision.cancelScheduledCheck) {
            sensorHandler.removeCallbacks(debounceRunnable)
        }
        if (decision.resetStillness) {
            consecutiveGyroDisturbances = 0
            accelTimestampNormalizer.reset()
            gyroTimestampNormalizer.reset()
            stillnessDetector.reset(now)
        }

        if (decision.acquireWakeLockMs != null) {
            acquireWakeLock(decision.acquireWakeLockMs)
        }

        if (decision.phase != FlipStateMachine.Phase.FLIPPED) {
            exitValidationActive = false
            pendingAutoLock = false
            sensorHandler.removeCallbacks(returnToLowPowerRunnable)
            sensorHandler.removeCallbacks(autoLockRunnable)
        }

        if (decision.scheduleCheckAtMs != null) {
            sensorHandler.removeCallbacks(debounceRunnable)
            val delay = (decision.scheduleCheckAtMs - now).coerceAtLeast(0L)
            sensorHandler.postDelayed(debounceRunnable, delay)
        }

        val targetMode = when {
            decision.useFastSensors -> SensorMode.FAST_SAMPLING
            decision.phase == FlipStateMachine.Phase.FLIPPED &&
                (decision.pendingTarget == FlipStateMachine.Target.UP || exitValidationActive) -> {
                SensorMode.EXIT_VALIDATION
            }
            decision.phase == FlipStateMachine.Phase.FLIPPED -> SensorMode.FLIPPED_LOW_POWER
            else -> SensorMode.IDLE_LISTENING
        }
        applySensorMode(targetMode)

        var deferWakeLockRelease = false

        if (decision.enterDnd) {
            _isFlippedDown.value = true
            when (enableDoNotDisturb()) {
                EnableDndResult.FAILED -> {
                    sensorHandler.removeCallbacks(autoLockRunnable)
                    pendingAutoLock = false
                    synchronized(dndLock) {
                        wasDndActivatedByService = false
                        persistState(active = false)
                        _isDndActive.value = false
                    }
                    _isFlippedDown.value = false
                    applyDecision(flipStateMachine.onEnterDndFailed())
                    return
                }
                EnableDndResult.STOPPING -> return
                EnableDndResult.ENABLED_WITH_PENDING_LOCK -> deferWakeLockRelease = true
                EnableDndResult.ENABLED -> Unit
            }
        }
        if (decision.exitDnd) {
            _isFlippedDown.value = false
            disableDoNotDisturb()
        }

        if (decision.releaseWakeLock && !deferWakeLockRelease && !exitValidationActive && !pendingAutoLock) {
            releaseWakeLock()
        }
    }

    private fun stopServiceDueToMissingDndPermission() {
        val stopTargetId = synchronized(lifecycleLock) {
            if (shuttingDown || activeInstance !== this || notifManager.isNotificationPolicyAccessGranted) {
                return
            }
            _isRunning.value = false
            sensorMode = SensorMode.STOPPED
            lastStartId
        }
        synchronized(dndLock) {
            if (activeInstance === this) {
                _isDndActive.value = false
                _isFlippedDown.value = false
            }
            wasDndActivatedByService = false
            persistState(active = false)
        }
        exitValidationActive = false
        pendingAutoLock = false
        consecutiveGyroDisturbances = 0
        hasOrientationSample = false
        lastOrientationTimestampMs = -1L
        hasProximitySample = false
        isProximityNear = false
        sensorHandler.removeCallbacksAndMessages(null)
        updateNotification(active = false)
        flipStateMachine.reset(startFlipped = false)
        applySensorMode(SensorMode.STOPPED, force = true)
        releaseWakeLock()

        val shouldStop = synchronized(lifecycleLock) {
            !shuttingDown &&
                !_isRunning.value &&
                lastStartId == stopTargetId &&
                !notifManager.isNotificationPolicyAccessGranted
        }
        if (shouldStop) {
            stopSelf(stopTargetId)
        }
    }

    private enum class EnableDndResult {
        ENABLED,
        ENABLED_WITH_PENDING_LOCK,
        FAILED,
        STOPPING,
    }

    private fun enableDoNotDisturb(): EnableDndResult {
        if (shuttingDown) return EnableDndResult.STOPPING
        if (!notifManager.isNotificationPolicyAccessGranted) {
            stopServiceDueToMissingDndPermission()
            return EnableDndResult.STOPPING
        }
        try {
            synchronized(dndLock) {
                if (shuttingDown) return EnableDndResult.STOPPING
                // Only turn DND on if it was not already active so manual/scheduled DND is preserved.
                val currentFilter = notifManager.currentInterruptionFilter
                if (currentFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                    notifManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                    if (notifManager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                        Log.w(TAG, "Failed to enable DND: interruption filter did not change.")
                        return EnableDndResult.FAILED
                    }
                    wasDndActivatedByService = true
                } else {
                    wasDndActivatedByService = false
                }

                persistState(active = true)
                if (activeInstance === this) {
                    _isDndActive.value = true
                }
            }
            updateNotification(active = true)
            triggerFlipDownHaptic()

            val shouldAutoLock = try {
                val autoLockPref = prefs.getBoolean(PrefsKeys.KEY_AUTO_LOCK_SCREEN, false)
                val accessibilityEnabled = ShhhLockAccessibilityService.isAccessibilityServiceEnabled(this)
                autoLockPref && accessibilityEnabled && powerManager.isInteractive
            } catch (e: Exception) {
                Log.w(TAG, "Failed to evaluate auto-lock state", e)
                false
            }

            if (shouldAutoLock) {
                acquireWakeLock(500L)
                sensorHandler.removeCallbacks(autoLockRunnable)
                pendingAutoLock = true
                sensorHandler.postDelayed(autoLockRunnable, 150L)
                return EnableDndResult.ENABLED_WITH_PENDING_LOCK
            }
            return EnableDndResult.ENABLED
        } catch (e: Exception) {
            Log.e(TAG, "Error enabling DND", e)
            return EnableDndResult.FAILED
        }
    }

    private fun disableDoNotDisturb() {
        if (!notifManager.isNotificationPolicyAccessGranted) {
            stopServiceDueToMissingDndPermission()
            return
        }
        var turnedOff = false
        synchronized(dndLock) {
            if (_isDndActive.value) {
                try {
                    if (wasDndActivatedByService &&
                        notifManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                    ) {
                        notifManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error disabling DND", e)
                } finally {
                    wasDndActivatedByService = false
                    persistState(active = false)
                    if (activeInstance === this) {
                        _isDndActive.value = false
                    }
                    turnedOff = true
                }
            }
        }
        if (turnedOff) {
            updateNotification(active = false)
            triggerFlipUpHaptic()
        }
    }

    private fun restoreDndIfNeeded() {
        synchronized(dndLock) {
            if (_isDndActive.value) {
                try {
                    if (notifManager.isNotificationPolicyAccessGranted &&
                        wasDndActivatedByService &&
                        notifManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                    ) {
                        notifManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error restoring DND state", e)
                } finally {
                    wasDndActivatedByService = false
                    persistState(active = false)
                    _isDndActive.value = false
                }
            }
        }
    }

    private fun persistState(active: Boolean) {
        prefs.edit {
            putBoolean(PrefsKeys.KEY_DND_ACTIVE, active)
            putBoolean(PrefsKeys.KEY_WAS_DND_ACTIVATED_BY_SERVICE, wasDndActivatedByService)
        }
    }

    private fun triggerFlipDownHaptic() {
        try {
            val vib = vibrator ?: return
            if (!vib.hasVibrator()) return
            val vibAttrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)

            if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)) {
                val composition = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f, 65)
                    .compose()
                vib.vibrate(composition, vibAttrs)
            } else {
                val timings = longArrayOf(0, 28, 65, 40)
                if (vib.hasAmplitudeControl()) {
                    val amplitudes = intArrayOf(0, 255, 0, 255)
                    vib.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1), vibAttrs)
                } else {
                    vib.vibrate(VibrationEffect.createWaveform(timings, -1), vibAttrs)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to trigger flip-down haptic", e)
        }
    }

    private fun triggerFlipUpHaptic() {
        try {
            val vib = vibrator ?: return
            if (!vib.hasVibrator()) return
            val vibAttrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)

            if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)) {
                val composition = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f)
                    .compose()
                vib.vibrate(composition, vibAttrs)
            } else {
                val timings = longArrayOf(0, 22)
                if (vib.hasAmplitudeControl()) {
                    val amplitudes = intArrayOf(0, 200)
                    vib.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1), vibAttrs)
                } else {
                    vib.vibrate(VibrationEffect.createWaveform(timings, -1), vibAttrs)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to trigger flip-up haptic", e)
        }
    }

    private fun createNotificationChannel() {
        val name = getString(R.string.channel_name)
        val desc = getString(R.string.channel_desc)
        val channel = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_MIN).apply {
            description = desc
            setShowBadge(false)
        }
        notifManager.createNotificationChannel(channel)
    }

    private fun updateNotification(active: Boolean) {
        try {
            if (notifManager.areNotificationsEnabled()) {
                notifManager.notify(NOTIFICATION_ID, buildNotification(active))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update notification", e)
        }
    }

    private fun buildNotification(active: Boolean): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_shhh)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        if (active) {
            builder
                .setContentTitle(getString(R.string.notif_active_title))
                .setContentText(getString(R.string.notif_active_desc))
        } else {
            builder
                .setContentTitle(getString(R.string.notif_idle_title))
                .setContentText(getString(R.string.notif_idle_desc))
        }

        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "shhh_service_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "ShhhService"

        private const val MAX_GYRO_DISTURBANCE = 0.50f
        private const val REQUIRED_DISTURBANCE_SAMPLES = 2
        // Keep accepted sensor clock skew strictly below StillnessDetector.maxSampleAgeMs (600 ms).
        private const val MAX_CLOCK_SKEW_MS = 300L
        private const val IDLE_BATCH_LATENCY_US = 500_000
        private const val EXIT_VALIDATION_TIMEOUT_MS = 1_000L
        private const val ORIENTATION_RETRY_DELAY_MS = 1_000L
        // Keep orientation samples bounded across UI-rate batched sensor delivery.
        private const val ORIENTATION_SAMPLE_MAX_AGE_MS = 1_000L

        @Volatile
        private var activeInstance: ShhhService? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _isFlippedDown = MutableStateFlow(false)
        val isFlippedDown: StateFlow<Boolean> = _isFlippedDown.asStateFlow()

        private val _isDndActive = MutableStateFlow(false)
        val isDndActive: StateFlow<Boolean> = _isDndActive.asStateFlow()
    }
}

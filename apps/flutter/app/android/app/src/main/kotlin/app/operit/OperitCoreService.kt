package app.operit


import android.app.Service


import app.operit.keep_alive.KeepAliveServiceHost


import android.content.Context


import android.content.Intent


import android.os.Build


import android.os.Handler


import android.os.IBinder


import android.os.Looper


import android.util.Log


import org.json.JSONObject


import java.util.concurrent.atomic.AtomicBoolean


class OperitCoreService : Service() {

    companion object {

        private const val TAG = "OperitCoreService"

        private const val notificationChannelId = "operit_core_runtime"

        private const val notificationId = 2401

        private const val actionStart = "app.operit.action.START_CORE_RUNTIME"

        private const val actionSchedule = "app.operit.action.DELIVER_HOST_EVENT_SCHEDULE"

        const val actionDevBoxStart = "app.operit.action.DEVBOX_START"

        const val actionDevBoxStop = "app.operit.action.DEVBOX_STOP"

        private const val extraSchedule = "schedule"

        private const val extraFiredAtMillis = "firedAtMillis"


        /** Starts the process-level Core foreground service. */

        fun start(context: Context) {

            val applicationContext = context.applicationContext

            val intent = Intent(applicationContext, OperitCoreService::class.java).apply {

                action = actionStart

            }

            startService(applicationContext, intent)

        }


        /**
         * Starts the Core foreground service and asks it to run the Dev Box
         * supervisor. Piggybacks on this service's existing keep-alive
         * notification and wake lock; no second foreground service is used.
         */

        fun startDevBox(context: Context) {

            val applicationContext = context.applicationContext

            val intent = Intent(applicationContext, OperitCoreService::class.java).apply {

                action = actionDevBoxStart

            }

            startService(applicationContext, intent)

        }


        /**
         * Asks the running Core service to stop only the Dev Box child.
         * Uses a plain startService so stopping never promotes a new
         * foreground service just to stop the supervisor; the service itself
         * is not stopped.
         */

        fun stopDevBox(context: Context) {

            val applicationContext = context.applicationContext

            val intent = Intent(applicationContext, OperitCoreService::class.java).apply {

                action = actionDevBoxStop

            }

            applicationContext.startService(intent)

        }


        /** Transfers an alarm to the service before entering the native task scheduler. */

        internal fun deliverSchedule(

            context: Context,

            schedule: AndroidHostEventSchedule,

            firedAtMillis: Long,

        ) {

            val applicationContext = context.applicationContext

            val intent = Intent(applicationContext, OperitCoreService::class.java).apply {

                action = actionSchedule

                putExtra(extraSchedule, schedule.toJson().toString())

                putExtra(extraFiredAtMillis, firedAtMillis)

            }

            startService(applicationContext, intent)

        }


        /** Starts the Android service using the required foreground-service API. */

        private fun startService(applicationContext: Context, intent: Intent) {

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

                applicationContext.startForegroundService(intent)

            } else {

                applicationContext.startService(intent)

            }

        }

    }


    private val mainHandler = Handler(Looper.getMainLooper())

    private val runtimeStartRequested = AtomicBoolean(false)

    private val destroyed = AtomicBoolean(false)

    private lateinit var runtimeHost: AndroidRuntimeHost


    /** Creates the foreground service and starts the persistent Runtime. */

    override fun onCreate() {

        super.onCreate()

        KeepAliveServiceHost.attach(

            this,

            notificationChannelId,

            notificationId,

            getString(R.string.operit_core_service_name),

            getString(R.string.operit_core_service_status),

            R.drawable.ic_stat_operit,

        )

        runtimeHost = AndroidCoreRuntime.get(applicationContext)

        ensureRuntimeStarted()

        DevBoxSupervisor.get(applicationContext).ensureRunningIfDesired()

    }


    /** Keeps the Core service active across task removal and process recreation. */

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        ensureRuntimeStarted()

        when (intent?.action) {

            actionDevBoxStart -> DevBoxSupervisor.get(applicationContext).start()

            actionDevBoxStop -> DevBoxSupervisor.get(applicationContext).stop()

            actionSchedule -> deliverScheduledEvent(intent)

            KeepAliveServiceHost.STOP_WORK_ACTION -> {

                val workId = requireNotNull(intent.getStringExtra(KeepAliveServiceHost.WORK_ID_EXTRA))

                runtimeHost.stopBackgroundWork(workId)

            }

            KeepAliveServiceHost.DISMISS_WORK_ACTION -> {

                val workId = requireNotNull(intent.getStringExtra(KeepAliveServiceHost.WORK_ID_EXTRA))

                KeepAliveServiceHost.dismissWork(workId)

            }

            else -> DevBoxSupervisor.get(applicationContext).ensureRunningIfDesired()

        }

        return START_STICKY

    }


    /** Dispatches the consumed alarm only after onCreate established foreground protection. */

    private fun deliverScheduledEvent(intent: Intent) {

        val schedule = AndroidHostEventSchedule.fromStored(

            JSONObject(requireNotNull(intent.getStringExtra(extraSchedule))),

        )

        check(intent.hasExtra(extraFiredAtMillis)) { "Scheduled event firing time is required" }

        val firedAtMillis = intent.getLongExtra(extraFiredAtMillis, 0L)

        val retain: (UndeliveredHostEventFire) -> Unit = {

            AndroidHostEventScheduler.retainUndelivered(applicationContext, it)

        }

        val submission = HostEventHandoff.submitDelivery(

            schedule = schedule,

            firedAtMillis = firedAtMillis,

            submitBackground = { fired, atMillis ->

                runtimeHost.runBackground {

                    val outcome = HostEventHandoff.completeDelivery(

                        schedule = fired,

                        firedAtMillis = atMillis,

                        emit = {

                            val response = JSONObject(OperitRuntimeNative.emitHostRuntimeEventSchedule(

                                runtimeHost.ensureRuntimeHandle(),

                                fired.scheduleId,

                                fired.nextFireAtMillis,

                                atMillis,

                            ))

                            check(response.getBoolean("ok")) {

                                response.optString("error", "Core rejected Android host event schedule")

                            }

                        },

                        retain = retain,

                    )

                    AndroidHostEventScheduler.recordHandoffOutcome(applicationContext, fired.scheduleId, outcome)

                }

            },

            retain = retain,

        )

        AndroidHostEventScheduler.recordHandoffOutcome(applicationContext, schedule.scheduleId, submission)

    }


    /**
     * Task swipe-away must not stop the Dev Box daemon: the service is
     * stopWithTask=false, but some OEM builds still tear down services
     * on task removal. Re-assert desired state instead of dying quietly.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved; keeping core/devbox running")
        DevBoxSupervisor.get(applicationContext).ensureRunningIfDesired()
        super.onTaskRemoved(rootIntent)
    }

    /** Exposes no binder because Flutter communicates through its platform channel. */

    override fun onBind(intent: Intent?): IBinder? = null


    /** Releases Android event receivers owned by the foreground service. */

    override fun onDestroy() {

        destroyed.set(true)

        DevBoxSupervisor.get(applicationContext).stopChildForServiceDestroy()

        HostEventBridge.clear(applicationContext)

        KeepAliveServiceHost.detach(this)

        super.onDestroy()

    }


    /** Starts Runtime initialization once and installs system event receivers. */

    private fun ensureRuntimeStarted() {

        if (!runtimeHost.isStorageConfigured()) {

            Log.i(TAG, "Core Runtime startup waiting for Flutter storage roots")

            return

        }

        if (!runtimeStartRequested.compareAndSet(false, true)) {

            return

        }

        runtimeHost.runBackground {

            try {

                runtimeHost.ensureRuntimeHandle()

                mainHandler.post {

                    if (!destroyed.get()) {

                        HostEventBridge.startHostEventReceivers(

                            applicationContext,

                            runtimeHost::emitRuntimeEvent,

                        )

                    }

                }

            } catch (error: Throwable) {

                Log.e(TAG, "Core Runtime startup failed", error)

                mainHandler.post { stopSelf() }

                NativeCrashActivity.start(

                    applicationContext,

                    "Core Runtime startup failed\n\n${error.stackTraceToString()}",

                )

            }

        }

    }

}

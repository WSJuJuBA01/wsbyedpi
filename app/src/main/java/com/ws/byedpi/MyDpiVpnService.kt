package com.ws.byedpi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import hev.htproxy.TProxyService
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class MyDpiVpnService : VpnService() {

    companion object {
        @Volatile
        var isRunning = false

        @Volatile
        var lastError: String? = null

        /** Текущий этап запуска/автовыбора — показывается в самом приложении. */
        @Volatile
        var statusText: String? = null
            private set

        @Volatile
        var onStateChanged: (() -> Unit)? = null

        private const val TAG = "WSByeDPI"
        private const val SOCKS_PORT = 1080
        private const val MTU = 1500
        private const val CHANNEL_ID = "ws_vpn"
        private const val NOTIF_ID = 1
        private const val NOTIF_ERR_ID = 2
        private const val PROBE_PORT = 1180
        private const val PROBE_TIMEOUT_MS = 5500
        private const val DEFAULT_STRATEGY =
            "profiles=main;udp-fake=kind=quic,count=3,ttl=3;" +
                "udp-fake=kind=stun,count=3,ttl=3;" +
                "udp-fake=kind=zero,count=3,ttl=3"
    }

    private data class AutoScore(
        val generalIndex: Int,
        val passed: Int,
        val total: Int,
        val avgMs: Long
    )

    private sealed class AutoPick {
        data class Ok(val generalIndex: Int, val strategy: String) : AutoPick()
        data class Failed(val message: String) : AutoPick()
        object Cancelled : AutoPick()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestSeq = AtomicLong(0L)
    private val stateLock = Any()

    // Все команды START/STOP выполняются строго по очереди одним потоком.
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WSByeDPI-VpnControl").apply { isDaemon = true }
    }

    @Volatile
    private var destroyed = false

    private var vpnInterface: ParcelFileDescriptor? = null
    private var proxyProcess: Process? = null
    private var tunnelStarted = false

    private fun d(msg: String) {
        Log.i(TAG, msg)
        DebugLog.log(this, msg)
    }

    // ---------- Уведомление ----------

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "Статус WSByeDPI",
                            NotificationManager.IMPORTANCE_LOW
                        )
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), flags
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, MyDpiVpnService::class.java).setAction("STOP"),
            flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("WSByeDPI")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Остановить", stopIntent)
            .build()
    }

    private fun enterForeground(text: String) {
        ensureChannel()
        val n = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (t: Throwable) {
            d("startForeground failed: $t")
        }
    }

    private fun leaveForeground() {
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    /** Прогресс показываем в приложении, уведомление не трогаем. */
    private fun setAppStatus(text: String?) {
        statusText = text
        notifyState()
    }

    private fun showError(text: String) {
        try {
            ensureChannel()
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("WSByeDPI: ошибка")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIF_ERR_ID, n)
        } catch (_: Throwable) {
        }
    }

    private fun notifyState() {
        try {
            TileService.requestListeningState(
                this, ComponentName(this, VpnTileService::class.java)
            )
        } catch (_: Throwable) {
        }
        try {
            mainHandler.post {
                try {
                    onStateChanged?.invoke()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------- Команды ----------

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                "START" -> {
                    val apps = intent.getStringArrayListExtra("TARGET_APPS") ?: arrayListOf()
                    val allApps = intent.getBooleanExtra("ALL_APPS", false)
                    val strategy = intent.getStringExtra("ARGS") ?: ""
                    val auto = intent.getBooleanExtra("AUTO", false)
                    val token = requestSeq.incrementAndGet()
                    enterForeground("Запуск…")
                    setAppStatus("Запуск…")
                    enqueueWorker {
                        startAll(token, apps, allApps, strategy, auto)
                    }
                }
                "STOP" -> {
                    val token = requestSeq.incrementAndGet()
                    enterForeground("Остановка…")
                    setAppStatus("Остановка…")
                    enqueueWorker {
                        stopAndFinish(token)
                    }
                }
                else -> {
                    if (!isRunning) {
                        mainHandler.post {
                            leaveForeground()
                            stopSelf()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            d("onStartCommand: ${Log.getStackTraceString(t)}")
            try {
                leaveForeground()
                stopSelf()
            } catch (_: Throwable) {
            }
        }
        return START_NOT_STICKY
    }

    private fun enqueueWorker(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (t: Throwable) {
                    d("VPN worker exception: ${Log.getStackTraceString(t)}")
                    synchronized(stateLock) {
                        stopInternalLocked()
                    }
                    lastError = "Сбой службы VPN: ${t.javaClass.simpleName}: ${t.message}"
                    mainHandler.post {
                        showError(lastError ?: "Сбой службы VPN")
                        leaveForeground()
                        stopSelf()
                        notifyState()
                    }
                }
            }
        } catch (t: Throwable) {
            d("enqueueWorker failed: $t")
            lastError = "Служба VPN уже остановлена"
            notifyState()
        }
    }

    private fun waitForPort(port: Int, timeoutMs: Long, proc: Process, token: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive || requestSeq.get() != token || destroyed) return false
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 200)
                }
                if (!proc.isAlive || requestSeq.get() != token || destroyed) return false
                return true
            } catch (_: Throwable) {
            }
            try {
                Thread.sleep(80)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun stopProcess(proc: Process) {
        try {
            proc.destroyForcibly()
        } catch (_: Throwable) {
        }
        try {
            val deadline = System.currentTimeMillis() + 1000
            while (proc.isAlive && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(20)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (!proc.isAlive) {
                try {
                    proc.waitFor()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun runAutoSelect(token: Long, bin: File): AutoPick {
        setAppStatus("Автовыбор: проверяю интернет…")
        val controlHost = Diagnostics.targets.firstOrNull { it.control }?.host
            ?: "www.wikipedia.org"
        val control = Diagnostics.check(controlHost, viaProxy = false, timeoutMs = 3000)
        if (requestSeq.get() != token || destroyed) return AutoPick.Cancelled
        if (!control.ok) {
            return AutoPick.Failed(
                "Автовыбор: нет интернета ($controlHost: ${control.error ?: "контроль не прошёл"})"
            )
        }

        val targets = Diagnostics.targets.filter { !it.control && it.bypassable }
        if (targets.isEmpty()) return AutoPick.Failed("Автовыбор: нет сайтов для проверки")
        val fakeSni = Config.fakeSni(this)
        val candidates = Config.generals.withIndex().filter { it.value.auto }
        if (candidates.isEmpty()) return AutoPick.Failed("Автовыбор: нет кандидатов")
        val total = candidates.size
        val pool = Executors.newFixedThreadPool(targets.size) { r ->
            Thread(r, "wsdpi-probe").apply { isDaemon = true }
        }
        var best: AutoScore? = null
        var bestStrategy = ""
        var step = 0
        try {
            for ((index, general) in candidates) {
                if (requestSeq.get() != token || destroyed) return AutoPick.Cancelled
                step++
                setAppStatus("Автовыбор $step/$total: ${general.title}…")
                val candidate = general.build(fakeSni)
                val score = probeGeneral(token, bin, index, candidate, targets, pool)
                    ?: return AutoPick.Cancelled
                val avgText = if (score.passed > 0) "${score.avgMs}ms" else "-"
                d(
                    "auto ${general.title}: ${score.passed}/${score.total} " +
                        "avg=$avgText"
                )
                val cur = best
                if (cur == null ||
                    score.passed > cur.passed ||
                    (score.passed == cur.passed && score.avgMs < cur.avgMs)
                ) {
                    best = score
                    bestStrategy = candidate
                }
                // Лучше «все сайты» уже не будет — не гоняем остальные пресеты.
                if (score.total > 0 && score.passed == score.total) break
            }
        } finally {
            try {
                pool.shutdownNow()
            } catch (_: Throwable) {
            }
        }
        if (requestSeq.get() != token || destroyed) return AutoPick.Cancelled
        val winner = best ?: return AutoPick.Failed("Автовыбор: не удалось проверить general")
        if (bestStrategy.isBlank()) {
            bestStrategy = Config.generals[winner.generalIndex].build(fakeSni)
        }
        try {
            Config.setAutoBest(this, winner.generalIndex, winner.passed, winner.total)
        } catch (_: Throwable) {
        }
        d(
            "auto winner: general ${winner.generalIndex + 1} " +
                "(${winner.passed}/${winner.total}, avg ${winner.avgMs} мс)"
        )
        setAppStatus(
            "Автовыбор: general ${winner.generalIndex + 1} " +
                "(${winner.passed}/${winner.total})"
        )
        return AutoPick.Ok(winner.generalIndex, bestStrategy)
    }

    /** Возвращает null, если запуск отменили (STOP или новый START). */
    private fun probeGeneral(
        token: Long,
        bin: File,
        generalIndex: Int,
        strategy: String,
        targets: List<Target>,
        pool: ExecutorService
    ): AutoScore? {
        if (requestSeq.get() != token || destroyed) return null
        val proc = try {
            ProcessBuilder(
                bin.absolutePath,
                "-l", "127.0.0.1",
                "-p", PROBE_PORT.toString(),
                "-s", strategy
            ).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            d("auto probe start failed: ${t.message}")
            return AutoScore(generalIndex, 0, targets.size, Long.MAX_VALUE)
        }
        val out = StringBuilder()
        startMonitor(proc, out)
        try {
            val ready = waitForPort(PROBE_PORT, 2000, proc, token)
            if (requestSeq.get() != token || destroyed) return null
            if (!ready) {
                d("auto probe not ready: ${coreText(out).take(200)}")
                return AutoScore(generalIndex, 0, targets.size, Long.MAX_VALUE)
            }
            val futures = targets.map { target ->
                pool.submit(Callable<CheckResult> {
                    Diagnostics.check(
                        host = target.host,
                        viaProxy = true,
                        timeoutMs = PROBE_TIMEOUT_MS,
                        proxyPort = PROBE_PORT
                    )
                })
            }
            val results = futures.map { f ->
                try {
                    f.get()
                } catch (_: Throwable) {
                    CheckResult(false, 0, "ошибка проверки")
                }
            }
            if (requestSeq.get() != token || destroyed) return null
            val passed = results.count { it.ok }
            val avg = if (passed > 0) {
                results.filter { it.ok }.sumOf { it.ms } / passed.toLong()
            } else {
                Long.MAX_VALUE
            }
            return AutoScore(generalIndex, passed, targets.size, avg)
        } finally {
            stopProcess(proc)
        }
    }

    private fun startAll(
        token: Long,
        apps: List<String>,
        allApps: Boolean,
        strategy: String,
        auto: Boolean
    ) {
        if (destroyed || requestSeq.get() != token) return

        synchronized(stateLock) {
            stopInternalLocked()
        }
        setAppStatus(if (auto) "Автовыбор…" else "Запуск…")
        lastError = null
        val cleanStrategy = strategy.trim()
        d(
            "---- START (all=$allApps apps=${apps.size} auto=$auto) " +
                "strategy=${if (auto) "<auto>" else cleanStrategy} ----"
        )

        if (!allApps && apps.isEmpty()) {
            finishFailed(token, "Не выбрано ни одного приложения")
            return
        }

        val bin = File(applicationInfo.nativeLibraryDir, "libwsdpi.so")
        d("core: ${bin.absolutePath} exists=${bin.exists()} canExec=${bin.canExecute()}")
        if (!bin.exists()) {
            finishFailed(token, "libwsdpi.so не найден. Пересобери APK через GitHub Actions")
            return
        }

        var activeStrategy = cleanStrategy
        if (auto) {
            when (val pick = runAutoSelect(token, bin)) {
                AutoPick.Cancelled -> return
                is AutoPick.Failed -> {
                    if (requestSeq.get() == token && !destroyed) {
                        finishFailed(token, pick.message)
                    }
                    return
                }
                is AutoPick.Ok -> {
                    activeStrategy = pick.strategy
                    d("auto selected general ${pick.generalIndex + 1}: $activeStrategy")
                }
            }
        }
        if (requestSeq.get() != token || destroyed) return
        if (activeStrategy.isBlank()) activeStrategy = DEFAULT_STRATEGY

        val cmd = listOf(
            bin.absolutePath,
            "-l", "127.0.0.1",
            "-p", SOCKS_PORT.toString(),
            "-s", activeStrategy
        )
        val proc = try {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            finishFailed(token, "Не удалось запустить ядро wsdpi: ${t.message}")
            return
        }
        synchronized(stateLock) {
            proxyProcess = proc
        }
        val coreOut = StringBuilder()
        startMonitor(proc, coreOut)

        val ready = waitForPort(SOCKS_PORT, 5000, proc, token)
        if (requestSeq.get() != token || destroyed) {
            synchronized(stateLock) {
                if (proxyProcess === proc) stopInternalLocked() else proc.destroyForcibly()
            }
            return
        }
        if (!ready) {
            val detail = if (!proc.isAlive) {
                val text = coreText(coreOut)
                "Ядро wsdpi завершилось" + if (text.isNotEmpty()) ": ${text.take(300)}" else ""
            } else {
                "Ядро wsdpi не открыло порт $SOCKS_PORT за 5 сек"
            }
            finishFailed(token, detail)
            return
        }
        d("core is listening on 127.0.0.1:$SOCKS_PORT")

        val builder = Builder()
            .setSession("WSByeDPI")
            .setMtu(MTU)
            .addAddress("198.18.0.1", 32)
            .addDnsServer("198.18.0.2")
            .addRoute("0.0.0.0", 0)

        if (allApps) {
            try {
                builder.addDisallowedApplication(packageName)
            } catch (t: Throwable) {
                d("disallow self failed: $t")
            }
        } else {
            var added = 0
            for (pkg in apps) {
                if (pkg == packageName) continue
                try {
                    builder.addAllowedApplication(pkg.trim())
                    added++
                } catch (t: Throwable) {
                    d("skip package $pkg: $t")
                }
            }
            if (added == 0) {
                finishFailed(token, "Ни одно из выбранных приложений не найдено")
                return
            }
        }

        val pfd = try {
            builder.establish()
        } catch (t: Throwable) {
            d("establish failed: ${Log.getStackTraceString(t)}")
            null
        }
        if (pfd == null) {
            finishFailed(token, "Не удалось создать VPN (нет разрешения?)")
            return
        }
        synchronized(stateLock) {
            vpnInterface = pfd
        }
        if (requestSeq.get() != token || destroyed) {
            synchronized(stateLock) {
                stopInternalLocked()
            }
            return
        }
        d("VPN established, fd=${pfd.fd}")

        val yaml = """
            tunnel:
              mtu: ${MTU}
              ipv4: 198.18.0.1
            socks5:
              port: ${SOCKS_PORT}
              address: 127.0.0.1
              udp: 'udp'
            mapdns:
              address: 198.18.0.2
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: 10000
            misc:
              log-level: warn
        """.trimIndent()

        try {
            val cfg = File(filesDir, "tproxy.yml")
            cfg.writeText(yaml)
            try {
                if (TProxyService.TProxyIsRunning()) TProxyService.TProxyStopService()
            } catch (_: Throwable) {
            }
            val ok = TProxyService.TProxyStartService(cfg.absolutePath, pfd.fd)
            d("TProxyStartService returned $ok")
            var cancelled = false
            var coreDead = false
            synchronized(stateLock) {
                if (ok) tunnelStarted = true
                if (!ok) {
                    stopInternalLocked()
                } else if (destroyed || requestSeq.get() != token) {
                    stopInternalLocked()
                    cancelled = true
                } else if (!proc.isAlive) {
                    stopInternalLocked()
                    coreDead = true
                } else {
                    isRunning = true
                }
            }
            if (!ok) {
                finishFailed(token, "tun2socks не запустился")
                return
            }
            if (cancelled) return
            if (coreDead) {
                val text = coreText(coreOut)
                finishFailed(
                    token,
                    "Ядро wsdpi завершилось" + if (text.isNotEmpty()) ": ${text.take(300)}" else ""
                )
                return
            }
            if (requestSeq.get() != token) {
                synchronized(stateLock) {
                    stopInternalLocked()
                }
                return
            }
            d("tunnel started OK")
            updateNotification(
                if (allApps) "Работает · все приложения"
                else "Работает · приложений: ${apps.size}"
            )
            setAppStatus(null)
        } catch (t: Throwable) {
            d("tunnel start failed: ${Log.getStackTraceString(t)}")
            finishFailed(token, "Ошибка tun2socks: ${t.message}")
        }
    }

    private fun coreText(out: StringBuilder): String =
        synchronized(out) { out.toString().trim() }

    private fun startMonitor(proc: Process, out: StringBuilder) {
        Thread {
            try {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        try {
                            Log.i(TAG, "wsdpi: $line")
                        } catch (_: Throwable) {
                        }
                        synchronized(out) {
                            if (out.length < 800) out.append(line).append('\n')
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            val code = try {
                proc.waitFor()
            } catch (_: Throwable) {
                -1
            }
            try {
                onCoreExit(proc, code, coreText(out))
            } catch (t: Throwable) {
                d("onCoreExit: ${Log.getStackTraceString(t)}")
            }
        }.apply {
            name = "wsdpi-monitor"
            isDaemon = true
            start()
        }
    }

    private fun onCoreExit(proc: Process, code: Int, output: String) {
        var token = 0L
        var message = ""
        synchronized(stateLock) {
            if (proxyProcess !== proc || !isRunning) return
            proxyProcess = null
            if (tunnelStarted) {
                try {
                    TProxyService.TProxyStopService()
                } catch (_: Throwable) {
                }
                tunnelStarted = false
            }
            try {
                vpnInterface?.close()
            } catch (_: Throwable) {
            }
            vpnInterface = null
            isRunning = false
            statusText = null
            try {
                Config.setWantVpn(this, false)
            } catch (_: Throwable) {
            }
            token = requestSeq.get()
            val tail = output.trim().take(300)
            message = "Ядро wsdpi остановилось (код $code)" +
                if (tail.isNotEmpty()) ": $tail" else ""
            lastError = message
        }
        d("core exited unexpectedly: $message")
        notifyState()
        mainHandler.post {
            if (destroyed || isRunning || requestSeq.get() != token) return@post
            showError(message)
            leaveForeground()
            stopSelf()
        }
    }

    /** Остановка по провалу запуска (вызывается из worker-потока). */
    private fun finishFailed(token: Long, message: String) {
        lastError = message
        statusText = null
        d("START FAILED: $message")
        try {
            Config.setWantVpn(this, false)
        } catch (_: Throwable) {
        }
        synchronized(stateLock) {
            stopInternalLocked()
        }
        if (requestSeq.get() != token || destroyed) {
            notifyState()
            return
        }
        mainHandler.post {
            if (destroyed || isRunning || requestSeq.get() != token) return@post
            showError(message)
            leaveForeground()
            stopSelf()
            notifyState()
        }
    }

    private fun stopAndFinish(token: Long) {
        d("STOP requested")
        statusText = null
        try {
            Config.setWantVpn(this, false)
        } catch (_: Throwable) {
        }
        synchronized(stateLock) {
            stopInternalLocked()
        }
        if (destroyed || requestSeq.get() != token) {
            notifyState()
            return
        }
        mainHandler.post {
            if (destroyed || requestSeq.get() != token || isRunning) return@post
            leaveForeground()
            stopSelf()
            notifyState()
        }
    }

    /** Вызывать только под stateLock. Идемпотентно. */
    private fun stopInternalLocked() {
        if (tunnelStarted) {
            try {
                TProxyService.TProxyStopService()
            } catch (_: Throwable) {
            }
            tunnelStarted = false
        }
        try {
            vpnInterface?.close()
        } catch (_: Throwable) {
        }
        vpnInterface = null
        val p = proxyProcess
        proxyProcess = null
        if (p != null) {
            try {
                p.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
        isRunning = false
        statusText = null
    }

    override fun onRevoke() {
        d("onRevoke")
        val token = requestSeq.incrementAndGet()
        try {
            Config.setWantVpn(this, false)
        } catch (_: Throwable) {
        }
        synchronized(stateLock) {
            stopInternalLocked()
        }
        leaveForeground()
        notifyState()
        mainHandler.post {
            if (requestSeq.get() == token) stopSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        requestSeq.incrementAndGet()
        destroyed = true
        synchronized(stateLock) {
            stopInternalLocked()
        }
        leaveForeground()
        notifyState()
        try {
            worker.shutdownNow()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}

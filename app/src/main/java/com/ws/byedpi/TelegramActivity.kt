
package com.ws.byedpi

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.switchmaterial.SwitchMaterial

class TelegramActivity : AppCompatActivity() {

    private val colorOffBg = Color.parseColor("#CBB8FF")
    private val colorOffIcon = Color.parseColor("#2A0F66")
    private val colorOnBg = Color.parseColor("#9FE0A0")
    private val colorOnIcon = Color.parseColor("#0B3D13")

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var fab: FloatingActionButton
    private lateinit var tvState: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvWarn: TextView
    private lateinit var tvLink: TextView
    private lateinit var tvManual: TextView
    private lateinit var tvSecret: TextView
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var tgPool: MaterialButtonToggleGroup
    private lateinit var swCf: SwitchMaterial
    private lateinit var etCf: EditText
    private lateinit var swAuto: SwitchMaterial
    private lateinit var swWake: SwitchMaterial
    private lateinit var tvBattery: TextView
    private lateinit var btnBattery: Button
    private lateinit var btnCheck: Button
    private lateinit var tvLog: TextView

    private var loading = true

    private val tick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return

            tvLog.text = TgProxyService.logText().ifBlank { "Лог пуст" }
            refresh()
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_telegram)

        fab = findViewById(R.id.fab)
        tvState = findViewById(R.id.tvState)
        tvStats = findViewById(R.id.tvStats)
        tvWarn = findViewById(R.id.tvWarn)
        tvLink = findViewById(R.id.tvLink)
        tvManual = findViewById(R.id.tvManual)
        tvSecret = findViewById(R.id.tvSecret)
        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        tgPool = findViewById(R.id.tgPool)
        swCf = findViewById(R.id.swCf)
        etCf = findViewById(R.id.etCf)
        swAuto = findViewById(R.id.swAuto)
        swWake = findViewById(R.id.swWake)
        tvBattery = findViewById(R.id.tvBattery)
        btnBattery = findViewById(R.id.btnBattery)
        btnCheck = findViewById(R.id.btnCheck)
        tvLog = findViewById(R.id.tvLog)

        findViewById<Button>(R.id.btnBack).setOnClickListener {
            finish()
        }

        etHost.setText(TgConfig.host(this))
        etPort.setText(TgConfig.port(this).toString())
        tvSecret.text = TgConfig.secret(this)
        swCf.isChecked = TgConfig.cf(this)
        etCf.setText(TgConfig.cfDomains(this))
        swAuto.isChecked = TgConfig.autostart(this)
        swWake.isChecked = TgConfig.wakeLock(this)

        tgPool.check(
            when (TgConfig.poolSize(this)) {
                2 -> R.id.btnPool2
                6 -> R.id.btnPool6
                else -> R.id.btnPool4
            }
        )

        updateLink()
        updateCfVisibility()

        etHost.doAfterTextChanged {
            if (!loading) {
                val value = it?.toString().orEmpty().trim()
                if (TgConfig.validHost(value)) {
                    TgConfig.setHost(this, value)
                }
                updateLink()
            }
        }

        etPort.doAfterTextChanged {
            if (!loading) {
                val port = it?.toString()?.toIntOrNull()
                if (port != null && port in 1024..65535) {
                    TgConfig.setPort(this, port)
                }
                updateLink()
            }
        }

        tgPool.addOnButtonCheckedListener { _, id, checked ->
            if (checked && !loading) {
                val size = when (id) {
                    R.id.btnPool2 -> 2
                    R.id.btnPool6 -> 6
                    else -> 4
                }
                TgConfig.setPoolSize(this, size)
            }
        }

        swCf.setOnCheckedChangeListener { _, enabled ->
            if (!loading) {
                TgConfig.setCf(this, enabled)
                updateCfVisibility()
            }
        }

        etCf.doAfterTextChanged {
            if (!loading) {
                TgConfig.setCfDomains(this, it?.toString().orEmpty())
            }
        }

        swAuto.setOnCheckedChangeListener { _, enabled ->
            if (!loading) {
                TgConfig.setAutostart(this, enabled)
            }
        }

        swWake.setOnCheckedChangeListener { _, enabled ->
            if (!loading) {
                TgConfig.setWakeLock(this, enabled)
            }
        }

        findViewById<Button>(R.id.btnRegen).setOnClickListener {
            tvSecret.text = TgConfig.regenSecret(this)
            updateLink()

            Toast.makeText(
                this,
                "Новый ключ. Перезапусти прокси и примени ссылку в Telegram заново",
                Toast.LENGTH_LONG
            ).show()
        }

        fab.setOnClickListener {
            try {
                when {
                    TgProxyService.isStopping -> {
                        return@setOnClickListener
                    }

                    TgProxyService.isRunning || TgProxyService.isStarting -> {
                        // Можно отменить запуск до того, как локальный сервер успел подняться.
                        startService(
                            Intent(this, TgProxyService::class.java)
                                .setAction("STOP")
                        )
                    }

                    else -> {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, TgProxyService::class.java)
                                .setAction("START")
                        )
                    }
                }
            } catch (t: Exception) {
                TgProxyService.log(
                    "Кнопка Proxy: ${t.javaClass.simpleName}: ${t.message}"
                )

                Toast.makeText(
                    this,
                    "Не удалось переключить Proxy: " +
                        (t.message ?: t.javaClass.simpleName),
                    Toast.LENGTH_LONG
                ).show()
            }

            refresh()
        }

        findViewById<Button>(R.id.btnApply).setOnClickListener {
            if (!TgProxyService.isRunning) {
                Toast.makeText(
                    this,
                    "Сначала включи прокси",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            try {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse(TgConfig.link(this))
                    )
                )
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Telegram не найден",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        findViewById<Button>(R.id.btnCopy).setOnClickListener {
            copy("ws-tg-link", TgConfig.link(this))
        }

        findViewById<Button>(R.id.btnCopySecret).setOnClickListener {
            copy("ws-tg-secret", "dd" + TgConfig.secret(this))
        }

        findViewById<Button>(R.id.btnCopyLog).setOnClickListener {
            copy("ws-tg-log", TgProxyService.logText())
        }

        btnBattery.setOnClickListener {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                try {
                    startActivity(
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    )
                } catch (_: Exception) {
                    Toast.makeText(
                        this,
                        "Открой настройки батареи вручную",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        btnCheck.setOnClickListener {
            runCheck()
        }

        loading = false
        refresh()
    }

    override fun onStart() {
        super.onStart()

        TgProxyService.onStateChanged = {
            if (!isFinishing && !isDestroyed) {
                refresh()
            }
        }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        updateBattery()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onStop() {
        TgProxyService.onStateChanged = null
        super.onStop()
    }

    private fun runCheck() {
        if (!btnCheck.isEnabled) return

        btnCheck.isEnabled = false

        Toast.makeText(
            this,
            "Проверяю маршруты, до 30 секунд…",
            Toast.LENGTH_SHORT
        ).show()

        val host = TgConfig.host(this)
        val port = TgConfig.port(this)
        val cf = TgConfig.cf(this)
        val domains = TgConfig.parseDomains(TgConfig.cfDomains(this))

        Thread({
            val checkEngine = TgProxyEngine(
                host,
                port,
                ByteArray(16),
                cf,
                domains,
                0
            ) { message ->
                TgProxyService.log(message)
            }

            val report = try {
                checkEngine.selfCheck()
            } catch (t: Throwable) {
                "Ошибка проверки: ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                try {
                    checkEngine.stop()
                } catch (_: Throwable) {
                }
            }

            TgProxyService.log("ПРОВЕРКА >>>\n$report")

            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    return@runOnUiThread
                }

                btnCheck.isEnabled = true

                AlertDialog.Builder(this)
                    .setTitle("Проверка маршрутов")
                    .setMessage(report)
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Копировать") { _, _ ->
                        copy("ws-tg-check", report)
                    }
                    .show()
            }
        }, "WSByeDPI-TelegramCheck").start()
    }

    private fun copy(label: String, text: String) {
        val clipboard =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        clipboard.setPrimaryClip(
            ClipData.newPlainText(label, text)
        )

        Toast.makeText(
            this,
            "Скопировано",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateLink() {
        tvLink.text = TgConfig.link(this)

        tvManual.text =
            "Вручную в Telegram: сервер ${TgConfig.host(this)}, " +
                "порт ${TgConfig.port(this)}, " +
                "секрет dd${TgConfig.secret(this)}"
    }

    private fun updateCfVisibility() {
        etCf.visibility = if (swCf.isChecked) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun updateBattery() {
        val power =
            getSystemService(Context.POWER_SERVICE) as PowerManager

        val ignoring =
            power.isIgnoringBatteryOptimizations(packageName)

        tvBattery.text = if (ignoring) {
            "✓ Ограничение батареи отключено"
        } else {
            "⚠ Система может усыплять прокси, из-за этого бывают обрывы"
        }

        btnBattery.visibility = if (ignoring) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    private fun refresh() {
        val running = TgProxyService.isRunning
        val starting = TgProxyService.isStarting
        val stopping = TgProxyService.isStopping

        fab.backgroundTintList = ColorStateList.valueOf(
            if (running) colorOnBg else colorOffBg
        )

        fab.imageTintList = ColorStateList.valueOf(
            if (running) colorOnIcon else colorOffIcon
        )

        fab.isEnabled = !stopping

        fab.contentDescription = when {
            stopping -> "Остановка"
            running || starting -> "Отключить"
            else -> "Подключить"
        }

        tvState.text = when {
            starting -> "Запуск локального Proxy…"
            stopping -> "Остановка локального Proxy…"
            running -> "Подключено · ${TgConfig.host(this)}:${TgConfig.port(this)}"
            TgProxyService.lastError != null -> "Ошибка запуска"
            else -> "Отключено"
        }

        tvState.setTextColor(
            when {
                running -> Color.parseColor("#81C784")
                starting || stopping -> Color.parseColor("#FFCC80")
                else -> Color.GRAY
            }
        )

        tvStats.visibility = if (running) {
            View.VISIBLE
        } else {
            View.GONE
        }

        tvStats.text = TgProxyService.stats()

        val badSecretCount = TgProxyService.badSecretHits

        if (running && badSecretCount > 0) {
            tvWarn.visibility = View.VISIBLE
            tvWarn.text =
                "⚠ Telegram подключается с другим ключом или к другому прокси " +
                    "($badSecretCount раз). Нажми «Применить в Telegram» ещё раз " +
                    "и удали старые прокси в настройках Telegram."
        } else {
            tvWarn.visibility = View.GONE
        }
    }
}

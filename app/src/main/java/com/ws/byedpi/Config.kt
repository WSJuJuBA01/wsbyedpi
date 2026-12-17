package com.ws.byedpi

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

object Config {
    const val PREFS = "ws_byedpi_prefs"
    const val DEFAULT_SNI = "www.google.com"
    const val AUTO_INDEX = 0
    private const val MODE_KEY = "MODE_V3"

    class Strategy(
        val title: String,
        val desc: String,
        /** false = мощная, но рискованная для скорости; автовыбор её пропускает. */
        val auto: Boolean = true,
        val build: (String) -> String
    )

    // UDP fake-пакеты для QUIC, STUN (Discord voice) и zero4.
    private const val UDP_FAKES =
        "udp-fake=kind=quic,count=3,ttl=3;" +
            "udp-fake=kind=stun,count=3,ttl=3;" +
            "udp-fake=kind=zero,count=3,ttl=3"

    // Для новых пресетов: те же fake-пакеты плюс короткий случайный шум.
    private const val UDP_FAKES_NOISE =
        "$UDP_FAKES;udp-noise=size=64,count=2,ttl=3"

    private fun fake(ttl: Int, sni: String, md5: Boolean = true): String {
        val m = if (md5) ",md5sig" else ""
        return "fake=end,ttl=$ttl$m,sni=$sni;$UDP_FAKES"
    }

    /** general 1..24 — обычные конфигурации, как в zapret. */
    val generals: List<Strategy> = listOf(
        Strategy(
            "general 1",
            "Умные профили по сайтам (YouTube, Discord, Facebook, X, LinkedIn, " +
                "SoundCloud, Speedtest) + UDP fake. Рекомендуется"
        ) { _ -> "profiles=main;$UDP_FAKES" },

        Strategy("general 2", "TLS record split + disorder, без fake-пакетов") { _ ->
            "tlsrec=2+s;disorder=1,midsld;$UDP_FAKES"
        },
        Strategy("general 3", "TLS record split + split ClientHello по SNI") { _ ->
            "tlsrec=2+s;split=1+s,midsld;$UDP_FAKES"
        },
        Strategy("general 4", "Fake TLS, TTL 4") { sni -> fake(4, sni) },
        Strategy("general 5", "Fake TLS, TTL 5") { sni -> fake(5, sni) },
        Strategy("general 6", "Fake TLS, TTL 6") { sni -> fake(6, sni) },
        Strategy("general 7", "Fake TLS, TTL 7") { sni -> fake(7, sni) },
        Strategy("general 8", "Fake TLS, TTL 10") { sni -> fake(10, sni) },
        Strategy("general 9", "Fake TLS, подмена SNI на max.ru, TTL 6") { _ ->
            fake(6, "max.ru")
        },
        Strategy("general 10", "Fake TLS, подмена SNI на ya.ru, TTL 6") { _ ->
            fake(6, "ya.ru")
        },
        Strategy("general 11", "Fake TLS, подмена SNI на vk.ru, TTL 6") { _ ->
            fake(6, "vk.ru")
        },
        Strategy("general 12", "Fake TLS, подмена SNI на gosuslugi.ru, TTL 6") { _ ->
            fake(6, "gosuslugi.ru")
        },
        Strategy("general 13", "Классика: disorder + split, без fake-пакетов") { _ ->
            "disorder=1,midsld;split=2+s;$UDP_FAKES"
        },
        Strategy("general 14", "TLS record split + OOB-байт в SNI") { _ ->
            "tlsrec=2+s;oob=3+s;$UDP_FAKES"
        },
        Strategy("general 15", "Block QUIC + tlsrec + disorder (YouTube по TCP)") { _ ->
            "block-quic;tlsrec=2+s;disorder=1,midsld;" +
                "udp-fake=kind=stun,count=3,ttl=3"
        },
        Strategy("general 16", "Disorder + OOB") { _ ->
            "tlsrec=2+s;disorder=1,midsld;oob=4+s;$UDP_FAKES"
        },
        Strategy("general 17", "Fake TLS без md5sig (TTL автоматически безопасный)") { sni ->
            fake(6, sni, md5 = false)
        },
        Strategy("general 18", "Простой split ClientHello (1+s и середина SNI)") { _ ->
            "split=1+s,midsld;$UDP_FAKES"
        },
        Strategy("general 19", "Block QUIC + Fake TLS") { sni ->
            "block-quic;fake=end,ttl=8,md5sig,sni=$sni;" +
                "udp-fake=kind=stun,count=3,ttl=3"
        },
        Strategy("general 20", "tlsrec + disorder + частые UDP fake") { _ ->
            "tlsrec=2+s;disorder=1,midsld;" +
                "udp-fake=kind=quic,count=5,ttl=3;" +
                "udp-fake=kind=stun,count=5,ttl=3;" +
                "udp-fake=kind=zero,count=3,ttl=3"
        },

        // ---- Zapret2-стиль: записи и SNI режутся на мелкие куски ----

        Strategy("general 21", "TLS-запись по 64 байта + UDP fake + шум") { _ ->
            "tlsrecfrag=64;$UDP_FAKES_NOISE"
        },
        Strategy(
            "general 22",
            "MSS 88 + drop-sack + split + SNI по 2 байта (сильный, вручную)",
            auto = false
        ) { _ ->
            "mss=88;drop-sack;split=host;frag=2;$UDP_FAKES"
        },
        Strategy("general 23", "Безопасный Fake TLS + split хвоста + UDP fake") { _ ->
            "fakesplit=endhost,ttl=auto,sni=random;$UDP_FAKES"
        },
        Strategy("general 24", "tlsrec + SNI по 1 байту + OOB в конце SNI + шум") { _ ->
            "tlsrec=2+s;split=host;frag=1;oob=endhost;$UDP_FAKES_NOISE"
        }
    )

    /** Первый пункт списка — автовыбор, дальше general 1..24. */
    val strategies: List<Strategy> = listOf(
        Strategy(
            "Автовыбор",
            "Тестирует general (кроме самого агрессивного) и запускает самый живой вариант"
        ) { "" }
    ) + generals

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(ctx: Context): Int {
        val prefs = p(ctx)
        if (!prefs.contains(MODE_KEY)) {
            val old = prefs.getInt("MODE_V2", 1).coerceIn(0, generals.size)
            // Старые 0 и 1 (дубли «Включил и забыл» / «Обход #1») -> general 1.
            // Старый «Обход #k» (k >= 2) -> general k (индекс k).
            val migrated = if (old <= 1) 1 else old.coerceAtMost(generals.size)
            prefs.edit().putInt(MODE_KEY, migrated).apply()
            return migrated
        }
        return prefs.getInt(MODE_KEY, 1).coerceIn(0, strategies.size - 1)
    }

    fun setMode(ctx: Context, v: Int) {
        p(ctx).edit().putInt(MODE_KEY, v.coerceIn(0, strategies.size - 1)).apply()
    }

    fun isAutoMode(ctx: Context): Boolean = !customOn(ctx) && mode(ctx) == AUTO_INDEX

    fun allApps(ctx: Context): Boolean = p(ctx).getBoolean("ALL_APPS", false)

    fun setAllApps(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean("ALL_APPS", v).apply()
    }

    fun apps(ctx: Context): Set<String> =
        HashSet(p(ctx).getStringSet("TARGET_APPS", emptySet()) ?: emptySet())

    fun setApps(ctx: Context, v: Set<String>) {
        p(ctx).edit().putStringSet("TARGET_APPS", HashSet(v)).apply()
    }

    fun fakeSni(ctx: Context): String {
        val s = p(ctx).getString("FAKE_SNI", DEFAULT_SNI)?.trim().orEmpty()
        return if (s.isEmpty()) DEFAULT_SNI else s
    }

    fun setFakeSni(ctx: Context, v: String) {
        val clean = v.replace(Regex("[^A-Za-z0-9.-]"), "")
        p(ctx).edit().putString("FAKE_SNI", clean).apply()
    }

    fun customOn(ctx: Context): Boolean = p(ctx).getBoolean("CUSTOM_STRATEGY_ON", false)

    fun setCustomOn(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean("CUSTOM_STRATEGY_ON", v).apply()
    }

    /** Своя строка стратегии для wsdpi (синтаксис: шаг=параметры;шаг=параметры). */
    fun customArgs(ctx: Context): String = p(ctx).getString("CUSTOM_STRATEGY", "") ?: ""

    fun setCustomArgs(ctx: Context, v: String) {
        p(ctx).edit().putString("CUSTOM_STRATEGY", v).apply()
    }

    /** Последний выбранный автовыбором general (0-based, -1 если ещё не запускался). */
    fun autoBestGeneral(ctx: Context): Int = p(ctx).getInt("AUTO_BEST_GENERAL", -1)

    fun autoBestPassed(ctx: Context): Int = p(ctx).getInt("AUTO_BEST_PASSED", 0)

    fun autoBestTotal(ctx: Context): Int = p(ctx).getInt("AUTO_BEST_TOTAL", 0)

    fun setAutoBest(ctx: Context, generalIndex: Int, passed: Int, total: Int) {
        p(ctx).edit()
            .putInt("AUTO_BEST_GENERAL", generalIndex)
            .putInt("AUTO_BEST_PASSED", passed)
            .putInt("AUTO_BEST_TOTAL", total)
            .apply()
    }

    fun currentStrategy(ctx: Context): String {
        val custom = customArgs(ctx).trim()
        if (customOn(ctx) && custom.isNotEmpty()) return custom
        val m = mode(ctx)
        if (m == AUTO_INDEX) {
            val best = autoBestGeneral(ctx)
            val idx = if (best in generals.indices) best else 0
            return generals[idx].build(fakeSni(ctx))
        }
        return strategies[m.coerceIn(0, strategies.size - 1)].build(fakeSni(ctx))
    }

    /** Оставлено для совместимости: теперь это строка стратегии, а не аргументы ByeDPI. */
    fun currentArgs(ctx: Context): String = currentStrategy(ctx)

    fun wantVpn(ctx: Context): Boolean = p(ctx).getBoolean("VPN_WANT", false)

    fun setWantVpn(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean("VPN_WANT", v).apply()
    }

    /** false, если нечего запускать (не выбраны приложения и не включён режим «все») */
    fun startVpn(ctx: Context): Boolean {
        val all = allApps(ctx)
        val apps = apps(ctx)
        if (!all && apps.isEmpty()) return false
        setWantVpn(ctx, true)
        val auto = isAutoMode(ctx)
        val intent = Intent(ctx, MyDpiVpnService::class.java).apply {
            action = "START"
            putStringArrayListExtra("TARGET_APPS", ArrayList(apps))
            putExtra("ALL_APPS", all)
            putExtra("AUTO", auto)
            putExtra("ARGS", if (auto) "" else currentStrategy(ctx))
        }
        return try {
            ContextCompat.startForegroundService(ctx, intent)
            true
        } catch (t: Throwable) {
            setWantVpn(ctx, false)
            DebugLog.log(ctx, "Не удалось запустить VPN-службу: $t")
            false
        }
    }

    fun stopVpn(ctx: Context) {
        setWantVpn(ctx, false)
        try {
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, MyDpiVpnService::class.java).setAction("STOP")
            )
        } catch (t: Throwable) {
            DebugLog.log(ctx, "Не удалось остановить VPN-службу: $t")
            try {
                if (MyDpiVpnService.isRunning) {
                    MyDpiVpnService.onStateChanged?.invoke()
                }
            } catch (_: Throwable) {
            }
        }
    }
}

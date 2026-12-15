package com.ws.byedpi

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

object Config {
    const val PREFS = "ws_byedpi_prefs"
    const val DEFAULT_SNI = "www.google.com"

    class Strategy(
        val title: String,
        val desc: String,
        val build: (String) -> String
    )

    // UDP fake-пакеты для QUIC, STUN (Discord voice) и zero4.
    private const val UDP_FAKES =
        "udp-fake=kind=quic,count=3,ttl=3;" +
            "udp-fake=kind=stun,count=3,ttl=3;" +
            "udp-fake=kind=zero,count=3,ttl=3"

    private fun fake(ttl: Int, sni: String, md5: Boolean = true): String {
        val m = if (md5) ",md5sig" else ""
        return "fake=end,ttl=$ttl$m,sni=$sni;$UDP_FAKES"
    }

    val strategies: List<Strategy> = listOf(
        Strategy(
            "Включил и забыл",
            "Fake TLS с подменой SNI + fake для QUIC/STUN. Начни с этого режима"
        ) { sni -> fake(8, sni) },

        Strategy("Обход #1", "Fake TLS с подменой SNI. Рекомендуется") { sni ->
            fake(8, sni)
        },
        Strategy("Обход #2", "TLS record split + disorder, без fake-пакетов") { _ ->
            "tlsrec=2+s;disorder=1,midsld;$UDP_FAKES"
        },
        Strategy("Обход #3", "TLS record split + split ClientHello по SNI") { _ ->
            "tlsrec=2+s;split=1+s,midsld;$UDP_FAKES"
        },
        Strategy("Обход #4", "Как #1, но TTL 4") { sni -> fake(4, sni) },
        Strategy("Обход #5", "Как #1, но TTL 5") { sni -> fake(5, sni) },
        Strategy("Обход #6", "Как #1, но TTL 6") { sni -> fake(6, sni) },
        Strategy("Обход #7", "Как #1, но TTL 7") { sni -> fake(7, sni) },
        Strategy("Обход #8", "Как #1, но TTL 10") { sni -> fake(10, sni) },
        Strategy("Обход #9", "Как #1, подмена SNI на max.ru") { _ -> fake(6, "max.ru") },
        Strategy("Обход #10", "Как #1, подмена SNI на ya.ru") { _ -> fake(6, "ya.ru") },
        Strategy("Обход #11", "Как #1, подмена SNI на vk.ru") { _ -> fake(6, "vk.ru") },
        Strategy("Обход #12", "Как #1, подмена SNI на gosuslugi.ru") { _ ->
            fake(6, "gosuslugi.ru")
        },
        Strategy("Обход #13", "Классика: disorder + split, без fake-пакетов") { _ ->
            "disorder=1,midsld;split=2+s;$UDP_FAKES"
        },
        Strategy("Обход #14", "TLS record split + OOB-байт в SNI") { _ ->
            "tlsrec=2+s;oob=3+s;$UDP_FAKES"
        },
        Strategy("Обход #15", "Заблокировать QUIC (UDP 443), YouTube пойдёт по TCP") { _ ->
            "block-quic;tlsrec=2+s;disorder=1,midsld;" +
                "udp-fake=kind=stun,count=3,ttl=3"
        },
        Strategy("Обход #16", "Disorder + OOB") { _ ->
            "tlsrec=2+s;disorder=1,midsld;oob=4+s;$UDP_FAKES"
        },
        Strategy("Обход #17", "Fake только по TTL, без md5sig") { sni ->
            fake(6, sni, md5 = false)
        },
        Strategy("Обход #18", "Простой split ClientHello (1+s и середина SNI)") { _ ->
            "split=1+s,midsld;$UDP_FAKES"
        },
        Strategy("Обход #19", "Block QUIC + Fake TLS") { sni ->
            "block-quic;fake=end,ttl=8,md5sig,sni=$sni;" +
                "udp-fake=kind=stun,count=3,ttl=3"
        },
        Strategy("Обход #20", "Максимальный: tlsrec + disorder + частые UDP fake") { _ ->
            "tlsrec=2+s;disorder=1,midsld;" +
                "udp-fake=kind=quic,count=5,ttl=3;" +
                "udp-fake=kind=stun,count=5,ttl=3;" +
                "udp-fake=kind=zero,count=3,ttl=3"
        }
    )

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(ctx: Context): Int =
        p(ctx).getInt("MODE_V2", 0).coerceIn(0, strategies.size - 1)

    fun setMode(ctx: Context, v: Int) {
        p(ctx).edit().putInt("MODE_V2", v).apply()
    }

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

    fun currentStrategy(ctx: Context): String {
        val custom = customArgs(ctx).trim()
        return if (customOn(ctx) && custom.isNotEmpty()) {
            custom
        } else {
            strategies[mode(ctx)].build(fakeSni(ctx))
        }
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
        val intent = Intent(ctx, MyDpiVpnService::class.java).apply {
            action = "START"
            putStringArrayListExtra("TARGET_APPS", ArrayList(apps))
            putExtra("ALL_APPS", all)
            putExtra("ARGS", currentStrategy(ctx))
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

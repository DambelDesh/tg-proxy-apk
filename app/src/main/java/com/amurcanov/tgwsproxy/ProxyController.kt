package com.amurcanov.tgwsproxy

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first

object ProxyController {
    private val requestSequence = java.util.concurrent.atomic.AtomicLong(0L)

    suspend fun startFromSavedSettings(
        context: Context,
        showInvalidPortToast: Boolean = false,
        recovering: Boolean = false
    ): Boolean {
        if (recovering && (!LifecycleDiagnostics.allowsRecovery(context, "activity") || ProxyService.serviceAlive.value)) return false
        val ticket = requestSequence.incrementAndGet()
        return try {
            val intent = buildStartIntent(context, showInvalidPortToast, recovering) ?: return false
            if (requestSequence.get() != ticket) return false
            if (recovering && (!LifecycleDiagnostics.wanted(context) || ProxyService.serviceAlive.value)) return false
            ContextCompat.startForegroundService(context, intent)
            ProxyTileService.requestSync(context)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LifecycleDiagnostics.event(context, "foreground_start_rejected recovery=$recovering type=${e.javaClass.simpleName}")
            false
        }
    }

    internal suspend fun buildStartIntent(
        context: Context,
        showInvalidPortToast: Boolean = false,
        recovering: Boolean = false
    ): Intent? {
        val settingsStore = SettingsStore(context)
        settingsStore.migrateLegacyDefaults()
        val portText = settingsStore.port.first()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535) {
            if (showInvalidPortToast) {
                Toast.makeText(context, context.getString(R.string.invalid_port), Toast.LENGTH_SHORT).show()
            }
            ProxyTileService.requestSync(context)
            return null
        }

        val bindIp = settingsStore.bindIp.first()
        val isExperimental = settingsStore.isExperimentalMode.first()
        val isDcAuto = settingsStore.isDcAuto.first()
        val poolSize = settingsStore.poolSize.first()
        val cfEnabled = settingsStore.cfproxyEnabled.first()
        val customCfDomainEnabled = settingsStore.customCfDomainEnabled.first()
        val customCfDomain = settingsStore.customCfDomain.first().trim()
        val secretKey = settingsStore.ensureSecretKey(allowGenerate = !recovering)
        if (secretKey == null) {
            LifecycleDiagnostics.event(context, "start_rejected invalid_or_missing_secret")
            if (showInvalidPortToast) Toast.makeText(context, context.getString(R.string.invalid_proxy_secret), Toast.LENGTH_SHORT).show()
            return null
        }

        val parsedIps = buildList {
            if (!isDcAuto) {
                appendDc(1, settingsStore.dc1.first())
                appendDc(2, settingsStore.dc2.first())
                appendDc(3, settingsStore.dc3.first())
                appendDc(4, settingsStore.dc4.first())

                if (isExperimental) {
                    appendDc(5, settingsStore.dc5.first())
                    appendDc(203, settingsStore.dc203.first())
                    appendDc(-1, settingsStore.dc1m.first())
                    appendDc(-2, settingsStore.dc2m.first())
                    appendDc(-3, settingsStore.dc3m.first())
                    appendDc(-4, settingsStore.dc4m.first())
                    appendDc(-5, settingsStore.dc5m.first())
                    appendDc(-203, settingsStore.dc203m.first())
                }
            }
        }.joinToString(",")

        return Intent(context, ProxyService::class.java).apply {
                action = ProxyService.ACTION_START
                putExtra(ProxyService.EXTRA_RECOVERY, recovering)
                putExtra(ProxyService.EXTRA_BIND_IP, bindIp)
                putExtra(ProxyService.EXTRA_PORT, port)
                putExtra(ProxyService.EXTRA_IPS, parsedIps)
                putExtra(ProxyService.EXTRA_POOL_SIZE, poolSize)
                putExtra(ProxyService.EXTRA_CFPROXY_ENABLED, cfEnabled)
                putExtra(ProxyService.EXTRA_CFPROXY_PRIORITY, true)
                putExtra(
                    ProxyService.EXTRA_CFPROXY_DOMAIN,
                    if (customCfDomainEnabled && cfEnabled) customCfDomain else ""
                )
                putExtra(ProxyService.EXTRA_SECRET_KEY, secretKey)
        }
    }

    fun stop(context: Context) {
        requestSequence.incrementAndGet()
        LifecycleDiagnostics.setWanted(context, false, "manual_stop")
        context.startService(
            Intent(context, ProxyService::class.java).apply {
                action = ProxyService.ACTION_STOP
            }
        )
        ProxyTileService.requestSync(context)
    }

    private fun MutableList<String>.appendDc(dc: Int, value: String) {
        val ip = value.trim()
        if (ip.isNotBlank()) {
            add("$dc:$ip")
        }
    }

}

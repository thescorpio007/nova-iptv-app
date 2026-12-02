package com.nova.iptv.player

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.nova.iptv.NovaApp
import com.nova.iptv.data.BootInfo

/**
 * VPN at start (Settings › Permissions & start-up). Android doesn't let Nova press "Connect" in another VPN app, so:
 *  - "open": at a box start Nova opens the chosen VPN app (it connects when opened, if it is set to), waits up to 30 s
 *    until a VPN is active, and comes back to the front;
 *  - "warn": when no VPN is active at start, a popup offers "Open VPN app" (10 s, then continues without).
 */
object VpnFirst {
    private var done = false

    fun run(a: Activity, fromBoot: Boolean) {
        if (done) return
        done = true
        val st = (a.applicationContext as NovaApp).storage
        val mode = st.vpnMode
        if (mode == "off") return
        if (Vpn.isActive(a)) { if (fromBoot) BootInfo.add(a, "VPN already up"); return }
        val pkg = st.vpnPkg.ifBlank { Vpn.allVpnApps(a).firstOrNull()?.first.orEmpty() }
        val launch = pkg.takeIf { it.isNotBlank() }?.let { a.packageManager.getLeanbackLaunchIntentForPackage(it) ?: a.packageManager.getLaunchIntentForPackage(it) }
        if (mode == "open" && fromBoot && launch != null) {
            Log.i("NovaTest", "VPNFIRST opening $pkg")
            runCatching { a.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            val h = Handler(Looper.getMainLooper())
            val t0 = System.currentTimeMillis()
            val r = object : Runnable {
                override fun run() {
                    val up = Vpn.isActive(a)
                    val sec = (System.currentTimeMillis() - t0) / 1000
                    if (up || sec >= 30) {
                        BootInfo.add(a, if (up) "VPN was up after $sec s" else "VPN not up after 30 s")
                        Log.i("NovaTest", "VPNFIRST ${if (up) "up after $sec s" else "timeout"} → back to Nova")
                        runCatching {
                            a.startActivity(Intent(a, a.javaClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                        }
                        if (!up) Toast.makeText(a, "VPN is not connected — check your VPN app", Toast.LENGTH_LONG).show()
                    } else h.postDelayed(this, 1000)
                }
            }
            h.postDelayed(r, 3000)
            return
        }
        if (mode == "warn" || (mode == "open" && !fromBoot)) {
            val dlg = android.app.AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("🔒 VPN is not connected")
                .setMessage("Your VPN is off. Open the VPN app now? (Continues without it in 10 s.)")
                .setPositiveButton("Open VPN app") { _, _ ->
                    runCatching { a.startActivity((launch ?: Intent(android.provider.Settings.ACTION_VPN_SETTINGS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
                .setNegativeButton("Continue without", null)
                .create()
            dlg.show()
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { if (dlg.isShowing) dlg.dismiss() } }, 10_000)
        }
    }
}

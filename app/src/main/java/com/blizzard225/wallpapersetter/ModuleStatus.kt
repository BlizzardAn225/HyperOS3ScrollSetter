package com.blizzard225.wallpapersetter

import android.os.Handler
import android.os.Looper
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

object ModuleStatus : XposedServiceHelper.OnServiceListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val observers = linkedSetOf<(XposedService?) -> Unit>()
    private val connected = linkedSetOf<XposedService>()
    private var listenerRegistered = false

    val isActive: Boolean get() = connected.isNotEmpty()

    fun observe(observer: (XposedService?) -> Unit) {
        observers.add(observer)
        // The helper delivers its cached binders only on the first registration.
        if (!listenerRegistered) {
            listenerRegistered = true
            XposedServiceHelper.registerListener(this)
        }
        observer(connected.lastOrNull())
    }

    fun removeObserver(observer: (XposedService?) -> Unit) {
        observers.remove(observer)
    }

    override fun onServiceBind(service: XposedService) {
        mainHandler.post {
            if (connected.add(service)) notifyObservers()
        }
    }

    override fun onServiceDied(service: XposedService) {
        mainHandler.post {
            val wasCurrent = connected.lastOrNull() === service
            connected.remove(service)
            if (wasCurrent) notifyObservers()
        }
    }

    private fun notifyObservers() {
        val service = connected.lastOrNull()
        observers.toList().forEach { it(service) }
    }
}

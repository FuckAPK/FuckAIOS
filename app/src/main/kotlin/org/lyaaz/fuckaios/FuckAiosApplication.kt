package org.lyaaz.fuckaios

import android.app.Application
import org.lyaaz.fuckaios.config.XposedServiceHolder

class FuckAiosApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        XposedServiceHolder.init()
    }
}

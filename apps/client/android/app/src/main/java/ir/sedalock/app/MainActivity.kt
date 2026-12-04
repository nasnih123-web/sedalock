// SedaLock — MainActivity (Kotlin, converted from MainActivity.java).
//
// UNCOMPILED HERE: this VM has no Android SDK, no Java and no Kotlin compiler.
// This file has never been compiled. The first Gradle build on a machine with
// the Android SDK is the verification gate for every file in this module.
//
// Plugin registration (verified against the installed Capacitor 8.6.3
// sources in node_modules/@capacitor/android/capacitor/src/main/java/
// com/getcapacitor/BridgeActivity.java): BridgeActivity exposes
// registerPlugin(Class<? extends Plugin>), which adds the class to the
// Bridge.Builder BEFORE the bridge is created in load(). It must therefore
// be called before super.onCreate(...). The old Capacitor ≤2 pattern
// this.init(savedInstanceState, ArrayList{{ add(...) }}) does NOT exist in
// Capacitor 8 — BridgeActivity has no init() method — and must not be used.
// There is no auto-discovery for app-local plugins: without this call the
// TS registerPlugin('VoiceLock') would fall back to the web implementation.
package ir.sedalock.app

import android.os.Bundle
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(VoiceLockPlugin::class.java)
        super.onCreate(savedInstanceState)
    }
}

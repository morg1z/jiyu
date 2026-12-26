package com.haise.jiyu

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import androidx.work.Configuration
import dagger.hilt.android.testing.CustomTestApplication

/**
 * Základ testovací [Application] pro `@HiltAndroidTest`.
 *
 * `AndroidManifest.xml` schválně odstraňuje výchozí `WorkManagerInitializer`, protože
 * produkční `JiyuApp` dodává vlastní konfiguraci přes [Configuration.Provider]. Standardní
 * `HiltTestApplication` tohle rozhraní neimplementuje — jakmile Android během instrumentace
 * probudí dříve naplánovanou periodickou úlohu přes `SystemJobService`, testovací proces
 * spadne na `IllegalStateException: WorkManager is not initialized properly`.
 */
open class JiyuTestApplicationBase : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()
}

@CustomTestApplication(JiyuTestApplicationBase::class)
interface JiyuTestApplication

/**
 * Runner pro instrumentované testy.
 *
 * Bez něj se `androidTest` NESPUSTÍ vůbec: `build.gradle.kts` žádný
 * `testInstrumentationRunner` nedeklaroval, takže se použil dávno zastaralý výchozí
 * (`android.test.InstrumentationTestRunner`), který AndroidX testy neumí.
 *
 * Používá [JiyuTestApplication_Application] generovanou Hiltem nad [JiyuTestApplicationBase],
 * takže kromě `@HiltAndroidTest` injekce přežije i probuzení `WorkManager` / `SystemJobService`.
 */
class HiltTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader?, name: String?, context: Context?): Application =
        super.newApplication(cl, JiyuTestApplication_Application::class.java.name, context)
}

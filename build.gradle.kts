plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "1.9.24" apply false
}

tasks.register("testDebugUnitTest") {
    group = "verification"
    dependsOn(":app:testProductionDebugUnitTest")
}

tasks.register("lintDebug") {
    group = "verification"
    dependsOn(":app:lintProductionDebug", ":app:lintPilotDebug")
}

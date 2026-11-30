import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import selfpush.buildlogic.TARGET_SDK
import selfpush.buildlogic.configureAndroid

class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.application")
        extensions.configure<ApplicationExtension> {
            configureAndroid(this)
            defaultConfig.targetSdk = TARGET_SDK

            // foss uses UnifiedPush and no Google libraries. A play flavor
            // with Firebase Messaging waits until FCM is accepted.
            flavorDimensions += "distribution"
            productFlavors {
                create("foss") {
                    dimension = "distribution"
                }
            }
        }
    }
}

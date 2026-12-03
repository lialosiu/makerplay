import java.io.OutputStream
import javax.inject.Inject
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
    id("makerplay.android.library")
    id("makerplay.android.compose")
}

val ndkVersionValue = "28.2.13676358"

val applySdlEmbedPatch = tasks.register<ApplySdlEmbedPatch>("applySdlEmbedPatch") {
    sdlDirectory.set(layout.projectDirectory.dir("src/main/cpp/third-party/SDL"))
    patchFile.set(layout.projectDirectory.file("src/main/cpp/patches/sdl-android-embed-surface.patch"))
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(applySdlEmbedPatch)
    }
}

android {
    namespace = "io.github.gdlbo.makerplay.runtime.wolf"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        ndkVersion = ndkVersionValue
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation(project(":core:diagnostics"))
    implementation(project(":core:input"))
    implementation(project(":core:wolfformat"))
    implementation(project(":runtime:api"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.core)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

abstract class ApplySdlEmbedPatch @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Internal
    abstract val sdlDirectory: DirectoryProperty

    @get:InputFile
    abstract val patchFile: RegularFileProperty

    @TaskAction
    fun applyPatch() {
        val directory = sdlDirectory.get().asFile
        val patch = patchFile.get().asFile
        fun gitApply(vararg args: String): Int = execOperations.exec {
            workingDir = directory
            commandLine("git", "apply", *args, patch.absolutePath)
            isIgnoreExitValue = true
            standardOutput = OutputStream.nullOutputStream()
            errorOutput = OutputStream.nullOutputStream()
        }.exitValue
        check(patch.isFile && directory.resolve("CMakeLists.txt").isFile) {
            "SDL submodule or Android embedder patch is missing"
        }
        if (gitApply("--reverse", "--check") != 0) {
            check(gitApply("--check") == 0 && gitApply() == 0) {
                "Could not apply the SDL Android embedder patch; check the SDL submodule for conflicting changes"
            }
        }
    }
}

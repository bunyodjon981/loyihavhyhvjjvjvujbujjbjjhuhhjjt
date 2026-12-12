package com.example

import com.example.data.model.ProjectBuildType
import com.example.data.model.TargetOverride
import com.example.data.model.ZipFileEntry
import com.example.domain.ApkStorageHelper
import com.example.domain.ZipProjectInspector
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipAndApkExtractionTest {

    @Test
    fun `extracts apk wrapped inside zip artifact`() {
        val fakeApkPayload = "PK_FAKE_APK_CONTENT_12345".toByteArray()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("app-debug.apk"))
                zos.write(fakeApkPayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = zipBytes,
            fallbackBase = "TestApp"
        )

        assertNotNull(extracted)
        assertEquals("TestApp-debug.apk", extracted!!.first)
        assertArrayEquals(fakeApkPayload, extracted.second)
    }

    @Test
    fun `extracts windows exe wrapped inside github artifact zip`() {
        val fakeExePayload = "MZ_WINDOWS_EXE_PAYLOAD_999".toByteArray()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("dist/DesktopTool.exe"))
                zos.write(fakeExePayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = zipBytes,
            fallbackBase = "DesktopTool"
        )

        assertNotNull(extracted)
        assertEquals("DesktopTool.exe", extracted!!.first)
        assertEquals("EXE", ApkStorageHelper.detectArtifactType(extracted.first))
        assertArrayEquals(fakeExePayload, extracted.second)
    }

    @Test
    fun `extracts single arbitrary build output file from zip`() {
        val fakeJarPayload = "JAVA_JAR_BYTES".toByteArray()

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("output/my-service.jar"))
                zos.write(fakeJarPayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = zipBytes,
            fallbackBase = "Service"
        )

        assertNotNull(extracted)
        assertEquals("my-service.jar", extracted!!.first)
        assertEquals("JAR", ApkStorageHelper.detectArtifactType(extracted.first))
        assertArrayEquals(fakeJarPayload, extracted.second)
    }

    @Test
    fun `extracts apk from nested zip archive`() {
        val fakeApkPayload = "NESTED_APK_BYTES".toByteArray()

        val innerZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("release/my-app.apk"))
                zos.write(fakeApkPayload)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val outerZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("artifact.zip"))
                zos.write(innerZip)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val extracted = ApkStorageHelper.extractBestArtifactFromZipBytes(
            zipBytes = outerZip,
            fallbackBase = "NestedApp"
        )

        assertNotNull(extracted)
        assertEquals("my-app.apk", extracted!!.first)
        assertArrayEquals(fakeApkPayload, extracted.second)
    }

    @Test
    fun `detects python project and generates windows exe workflow`() {
        val entries = listOf(
            ZipFileEntry("MyTool/main.py", "import tkinter as tk\nprint('hi')".toByteArray()),
            ZipFileEntry("MyTool/requirements.txt", "requests==2.31.0".toByteArray())
        )

        val summary = ZipProjectInspector.analyzeRawEntries(
            rawEntries = entries,
            sourceFileName = "my_python_tool.zip",
            sourceUriString = "content://test/my_python_tool.zip",
            fallbackRepoName = "my-tool",
            targetOverride = TargetOverride.AUTO
        )

        assertEquals(ProjectBuildType.PYTHON_WINDOWS, summary.detectedBuildType)
        assertEquals("windows-python-exe.yml", summary.generatedWorkflowFileName)
        val workflow = summary.entries.firstOrNull {
            it.relativePath == ".github/workflows/windows-python-exe.yml"
        }
        assertNotNull(workflow)
        val yaml = workflow!!.bytes.toString(Charsets.UTF_8)
        assertTrue(yaml.contains("windows-latest"))
        assertTrue(yaml.contains("pyinstaller"))
        assertTrue(yaml.contains("dist/*.exe"))
    }

    @Test
    fun `detects android gradle project and generates android apk workflow`() {
        val entries = listOf(
            ZipFileEntry("App/settings.gradle.kts", """rootProject.name = "DemoApp"""".toByteArray()),
            ZipFileEntry("App/app/build.gradle.kts", """android { defaultConfig { applicationId = "com.demo.app" } }""".toByteArray())
        )

        val summary = ZipProjectInspector.analyzeRawEntries(
            rawEntries = entries,
            sourceFileName = "demo.zip",
            sourceUriString = "content://test/demo.zip",
            fallbackRepoName = "demo",
            targetOverride = TargetOverride.AUTO
        )

        assertEquals(ProjectBuildType.ANDROID_APK, summary.detectedBuildType)
        assertEquals("android-apk.yml", summary.generatedWorkflowFileName)
        assertTrue(summary.entries.any { it.relativePath == ".github/workflows/android-apk.yml" })
    }

    @Test
    fun `detects dotnet project and generates windows exe workflow`() {
        val entries = listOf(
            ZipFileEntry("WinApp.csproj", "<Project Sdk=\"Microsoft.NET.Sdk\"></Project>".toByteArray()),
            ZipFileEntry("Program.cs", "Console.WriteLine(\"Hi\");".toByteArray())
        )

        val summary = ZipProjectInspector.analyzeRawEntries(
            rawEntries = entries,
            sourceFileName = "winapp.zip",
            sourceUriString = "content://test/winapp.zip",
            fallbackRepoName = "winapp",
            targetOverride = TargetOverride.AUTO
        )

        assertEquals(ProjectBuildType.DOTNET_WINDOWS, summary.detectedBuildType)
        assertEquals("windows-dotnet-exe.yml", summary.generatedWorkflowFileName)
        assertTrue(summary.entries.any { it.relativePath == ".github/workflows/windows-dotnet-exe.yml" })
    }
}

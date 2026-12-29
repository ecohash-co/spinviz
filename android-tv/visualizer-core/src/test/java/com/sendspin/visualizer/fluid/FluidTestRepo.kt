package com.sendspin.visualizer.fluid

import java.io.File

/**
 * Locates the fluid single-source-of-truth inputs for the unit tests.
 *
 * Preferred source: the canonical `scripts/gen5-fluid/` dir, found by
 * walking upward from the working directory (host runs from the repo).
 * Fallback: the test-resource snapshots under `src/test/resources/gen5-fluid/`
 * — written by the SAME tool runs that emit FluidParams.kt / the shader
 * assets — because the builder container mounts only `android-tv/` and
 * cannot see the canonical dir.
 */
object FluidTestRepo {

    /** Repo root (dir containing scripts/gen5-fluid), or null in the container. */
    private val root: File? by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(8) {
            val d = dir ?: return@lazy null
            if (File(d, "scripts/gen5-fluid/params.json").isFile) return@lazy d
            dir = d.parentFile
        }
        null
    }

    /** The module dir (android-tv/visualizer-core), robust to Gradle cwd quirks. */
    val moduleDir: File by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(8) {
            val d = dir ?: return@lazy File(System.getProperty("user.dir"))
            if (File(d, "src/main/assets/shaders/fluid").isDirectory) return@lazy d
            val sub = File(d, "visualizer-core")
            if (File(sub, "src/main/assets/shaders/fluid").isDirectory) return@lazy sub
            val nested = File(d, "android-tv/visualizer-core")
            if (File(nested, "src/main/assets/shaders/fluid").isDirectory) return@lazy nested
            dir = d.parentFile
        }
        error("visualizer-core module dir not found from ${System.getProperty("user.dir")}")
    }

    private val testResources: File get() = moduleDir.resolve("src/test/resources/gen5-fluid")

    /** Canonical params.json bytes (repo canonical, else the tool snapshot). */
    fun paramsJson(): ByteArray {
        root?.let { return File(it, "scripts/gen5-fluid/params.json").readBytes() }
        return testResources.resolve("params.json").readBytes()
    }

    /** Golden conductor vectors (repo canonical, else the tool snapshot). */
    fun testVectorsJson(): String {
        root?.let {
            val f = File(it, "scripts/gen5-fluid/params/test_vectors.json")
            if (f.isFile) return f.readText()
        }
        return testResources.resolve("test_vectors.json").readText()
    }

    /** Canonical shader dir (repo canonical, else the tool snapshot). */
    fun shaderDir(): File {
        root?.let { return File(it, "scripts/gen5-fluid/shaders") }
        return testResources.resolve("shaders")
    }

    private val SHADER_EXT = setOf("frag", "vert", "glsl")

    /**
     * Every shader file the platform assets are expected to carry: the
     * canonical passes PLUS each material's display variant, which lives in
     * `materials/<id>/` canonically but is synced flat into the asset dir
     * (the hosts load a display pass by filename).
     *
     * In the builder container the canonical dirs are invisible, so this
     * falls back to the snapshot — which sync_shaders.sh writes with the same
     * flat layout as the assets, and therefore already contains both kinds.
     */
    fun canonicalShaderFiles(): List<File> {
        root?.let { r ->
            val base = File(r, "scripts/gen5-fluid/shaders")
                .listFiles().orEmpty().filter { it.extension in SHADER_EXT }
            val variants = File(r, "scripts/gen5-fluid/materials")
                .listFiles().orEmpty().flatMap { d ->
                    d.listFiles().orEmpty().filter {
                        it.name.startsWith("display_") && it.extension == "frag"
                    }
                }
            return (base + variants).sortedBy { it.name }
        }
        return testResources.resolve("shaders")
            .listFiles().orEmpty().filter { it.extension in SHADER_EXT }.sortedBy { it.name }
    }

    /** Material ids that ship an overlay (repo canonical, else the snapshot). */
    fun materialIds(): List<String> {
        root?.let { r ->
            return File(r, "scripts/gen5-fluid/materials").listFiles().orEmpty()
                .filter { File(it, "material_params.json").isFile }
                .map { it.name }.sorted()
        }
        return testResources.resolve("materials").listFiles().orEmpty()
            .filter { File(it, "material_params.json").isFile }
            .map { it.name }.sorted()
    }

    /** One material's overlay JSON bytes (repo canonical, else the snapshot). */
    fun materialParamsJson(id: String): ByteArray {
        root?.let {
            return File(it, "scripts/gen5-fluid/materials/$id/material_params.json").readBytes()
        }
        return testResources.resolve("materials/$id/material_params.json").readBytes()
    }
}

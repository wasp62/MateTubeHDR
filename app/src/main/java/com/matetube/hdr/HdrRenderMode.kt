package com.matetube.hdr

enum class HdrRenderMode(
    val id: Int,
    val label: String,
    val description: String,
    val vo: String,
    val gpuApi: String,
    val gpuContext: String
) {
    VULKAN_HDR10(
        id = 0,
        label = "Mod 1: Vulkan HDR10",
        description = "Doğrudan 10-bit BT.2020 PQ/HLG Vulkan çıkışı (Tandem OLED HDR parlaklığı)",
        vo = "gpu-next",
        gpuApi = "vulkan",
        gpuContext = "auto"
    ),
    VULKAN_P3_TONEMAP(
        id = 1,
        label = "Mod 2: Vulkan P3 Dinamik",
        description = "HarmonyOS HDR parlaklığını soluklaştırırsa Display-P3 + bt.2446a ton haritalama",
        vo = "gpu-next",
        gpuApi = "vulkan",
        gpuContext = "auto"
    ),
    OPENGL_NEXT_HDR(
        id = 2,
        label = "Mod 3: OpenGL Next HDR",
        description = "Vulkan açılmazsa OpenGL ES üzerinden gpu-next + libplacebo HDR/P3 motoru",
        vo = "gpu-next",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    OPENGL_CLASSIC(
        id = 3,
        label = "Mod 4: OpenGL Klasik",
        description = "En uyumlu mod: klasik OpenGL ES (vo=gpu) + 10-bit yazılım çözme",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    );

    companion object {
        fun fromId(id: Int): HdrRenderMode = entries.firstOrNull { it.id == id } ?: VULKAN_HDR10
    }
}

enum class TargetQuality(
    val id: Int,
    val label: String,
    val maxHeight: Int,
    val maxFps: Int
) {
    Q_1440P60(0, "1440p60 HDR", 1440, 60),
    Q_2160P30(1, "2160p30 HDR", 2160, 30),
    Q_2160P60(2, "2160p60 HDR", 2160, 60),
    Q_1080P60(3, "1080p60 HDR", 1080, 60);

    companion object {
        fun fromId(id: Int): TargetQuality = entries.firstOrNull { it.id == id } ?: Q_1440P60
    }
}

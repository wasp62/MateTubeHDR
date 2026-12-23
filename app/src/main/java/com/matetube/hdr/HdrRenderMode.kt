package com.matetube.hdr

enum class HdrRenderMode(
    val id: Int,
    val label: String,
    val description: String,
    val vo: String
) {
    VULKAN_HDR10(
        id = 0,
        label = "Mod 1: Vulkan HDR10",
        description = "Doğrudan 10-bit BT.2020 PQ/HLG Vulkan çıkışı (Tandem OLED HDR parlaklığı)",
        vo = "gpu-next"
    ),
    VULKAN_P3_TONEMAP(
        id = 1,
        label = "Mod 2: Vulkan P3 Dinamik",
        description = "HarmonyOS HDR parlaklığını soluklaştırırsa Display-P3 + bt.2446a dinamik ton haritalama",
        vo = "gpu-next"
    ),
    OPENGL_P3(
        id = 2,
        label = "Mod 3: OpenGL ES P3",
        description = "Vulkan uyumsuzluğu durumunda OpenGL ES 10-bit yazılım çözme + P3 renk alanı",
        vo = "gpu"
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

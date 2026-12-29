package com.matetube.hdr

enum class HdrRenderMode(
    val id: Int,
    val label: String,
    val description: String,
    val vo: String,
    val gpuApi: String,
    val gpuContext: String
) {
    GPU_BT2390_BALANCED(
        id = 0,
        label = "Mod 1: HDR Dengeli (BT.2390)",
        description = "Sıfır drop (60fps): Patlama yapmayan ITU-R BT.2390 + Display-P3",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_HABLE_CINEMA(
        id = 1,
        label = "Mod 2: HDR Sinematik (Hable)",
        description = "Sıfır drop (60fps): Zengin bulut/gökyüzü rengi ve derin siyahlar",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_REINHARD_SOFT(
        id = 2,
        label = "Mod 3: HDR Yumuşak (Reinhard)",
        description = "Sıfır drop (60fps): En yüksek parlak alan koruması (sıfır beyaz patlaması)",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_NEXT_TURBO(
        id = 3,
        label = "Mod 4: Next HDR (Turbo)",
        description = "libplacebo BT.2446a (rgb10_a2 + hızlı gamut + LUT 64 ile drop azaltılmış)",
        vo = "gpu-next",
        gpuApi = "opengl",
        gpuContext = "android"
    );

    companion object {
        fun fromId(id: Int): HdrRenderMode = entries.firstOrNull { it.id == id } ?: GPU_BT2390_BALANCED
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

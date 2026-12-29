package com.matetube.hdr

enum class HdrRenderMode(
    val id: Int,
    val label: String,
    val description: String,
    val vo: String,
    val gpuApi: String,
    val gpuContext: String
) {
    GPU_HABLE_BRIGHT(
        id = 0,
        label = "Mod 1: HDR Canlı (Hable+)",
        description = "Sıfır drop (60fps): Mod 2 ile aynı film eğrisi, gündüz için biraz daha parlak",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_HABLE_CINEMA(
        id = 1,
        label = "Mod 2: HDR Sinematik (Hable)",
        description = "Varsayılan — Sıfır drop (60fps): En dengeli bulut/gökyüzü rengi ve derin siyahlar",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_REINHARD_LUMA(
        id = 2,
        label = "Mod 3: HDR Yumuşak (Reinhard)",
        description = "Sıfır drop (60fps): Renk korumalı (luma) yumuşak parlak alan geçişi",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_MOBIUS_NATURAL(
        id = 3,
        label = "Mod 4: HDR Doğal (Mobius)",
        description = "Sıfır drop (60fps): gpu-next yerine akıcı vo=gpu üzerinde doğal ton haritalama",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    );

    companion object {
        fun fromId(id: Int): HdrRenderMode = entries.firstOrNull { it.id == id } ?: GPU_HABLE_CINEMA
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

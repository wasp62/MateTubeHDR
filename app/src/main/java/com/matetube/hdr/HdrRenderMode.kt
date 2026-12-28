package com.matetube.hdr

enum class HdrRenderMode(
    val id: Int,
    val label: String,
    val description: String,
    val vo: String,
    val gpuApi: String,
    val gpuContext: String
) {
    GPU_P3_BALANCED(
        id = 0,
        label = "Mod 1: HDR Dengeli (P3)",
        description = "Akıcı 60fps: vo=gpu + Display-P3 + bt.2446a (500 nit panel dengesi)",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_P3_VIVID(
        id = 1,
        label = "Mod 2: HDR Canlı (Spline)",
        description = "Akıcı 60fps: Yüksek parlaklık ve kontrastlı Spline HDR ton eğrisi",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_HDR10_RAW(
        id = 2,
        label = "Mod 3: Doğrudan HDR10 (PQ)",
        description = "Akıcı 60fps: Ham BT.2020 + PQ sinyalini doğrudan HDR penceresine gönderir",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    GPU_NEXT_LITE(
        id = 3,
        label = "Mod 4: Next HDR (Hafif)",
        description = "Deneysel: Compute shader kapalı (hdr-compute-peak=no) hafif libplacebo",
        vo = "gpu-next",
        gpuApi = "opengl",
        gpuContext = "android"
    );

    companion object {
        fun fromId(id: Int): HdrRenderMode = entries.firstOrNull { it.id == id } ?: GPU_P3_BALANCED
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

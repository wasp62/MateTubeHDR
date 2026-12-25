package com.matetube.hdr

enum class HdrRenderMode(
    val id: Int,
    val label: String,
    val description: String,
    val vo: String,
    val gpuApi: String,
    val gpuContext: String
) {
    HDR10_NEXT(
        id = 0,
        label = "Mod 1: HDR10 Next",
        description = "libplacebo gpu-next + HDR10 renk uzayı sinyali (Tandem OLED HDR penceresi)",
        vo = "gpu-next",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    P3_DYNAMIC_500(
        id = 1,
        label = "Mod 2: P3 Dinamik HDR",
        description = "Display-P3 + bt.2446a dinamik zirve hesaplama (500 nit panel kalibrasyonu)",
        vo = "gpu-next",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    P3_SPLINE_VIVID(
        id = 2,
        label = "Mod 3: P3 Spline Canlı",
        description = "Display-P3 + Spline ton eğrisi + yüksek kontrast kurtarma",
        vo = "gpu-next",
        gpuApi = "opengl",
        gpuContext = "android"
    ),
    OPENGL_CLASSIC(
        id = 3,
        label = "Mod 4: OpenGL Klasik",
        description = "En hafif/uyumlu mod: klasik vo=gpu + bt.2446a ton haritalama",
        vo = "gpu",
        gpuApi = "opengl",
        gpuContext = "android"
    );

    companion object {
        fun fromId(id: Int): HdrRenderMode = entries.firstOrNull { it.id == id } ?: HDR10_NEXT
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

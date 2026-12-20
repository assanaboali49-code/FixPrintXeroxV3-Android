package com.fixprint.plugin.data

enum class PrintProtocol(val label: String, val defaultPort: Int) {
    RAW_9100_NO_PJL("Raw 9100 (بدون PJL - PDF نقي)", 9100),
    RAW_9100("Raw 9100 + PJL (تحكم كامل)", 9100),
    IPP_631("IPP 631 (HTTP)", 631)
}

enum class PrinterBrand(val label: String) {
    XEROX("Xerox"),
    RICOH("Ricoh"),
    KYOCERA("Kyocera"),
    TOSHIBA("Toshiba"),
    BROTHER("Brother"),
    LEXMARK("Lexmark"),
    GENERIC("Generic / Other")
}

enum class PrinterProfile(val label: String, val brand: PrinterBrand, val defaultProtocol: PrintProtocol) {
    XEROX_ALTALINK("Xerox AltaLink (C80xx / B80xx)", PrinterBrand.XEROX, PrintProtocol.RAW_9100_NO_PJL),
    XEROX_VERSALINK("Xerox VersaLink (C4xx / B4xx / C7xx)", PrinterBrand.XEROX, PrintProtocol.RAW_9100_NO_PJL),
    XEROX_WORKCENTRE_78("Xerox WorkCentre (78xx / 75xx / 6605)", PrinterBrand.XEROX, PrintProtocol.RAW_9100),
    XEROX_PHASER("Xerox Phaser (6510 / 7800)", PrinterBrand.XEROX, PrintProtocol.RAW_9100),
    RICOH("Ricoh / Aficio", PrinterBrand.RICOH, PrintProtocol.RAW_9100),
    KYOCERA("Kyocera / TASKalfa", PrinterBrand.KYOCERA, PrintProtocol.RAW_9100),
    TOSHIBA("Toshiba e-STUDIO", PrinterBrand.TOSHIBA, PrintProtocol.RAW_9100),
    BROTHER("Brother", PrinterBrand.BROTHER, PrintProtocol.IPP_631),
    LEXMARK("Lexmark", PrinterBrand.LEXMARK, PrintProtocol.RAW_9100),
    GENERIC("Generic / Other", PrinterBrand.GENERIC, PrintProtocol.RAW_9100_NO_PJL)
}

enum class ScanSourceOption(val label: String) {
    AUTO("تلقائي (فيدر أو زجاج)"),
    ADF("الفيدر (ADF)"),
    PLATEN("الزجاج (Platen)")
}

enum class CopyDuplexOption(val label: String, val scanDuplex: Boolean, val printDuplexMode: Int) {
    ONE_TO_ONE("1 → 1 (وجه واحد)", false, 0),
    ONE_TO_TWO("1 → 2 (أصل وجه / طبع وش وضهر)", false, 1),
    TWO_TO_ONE("2 → 1 (أصل وش وضهر / طبع وجه واحد)", true, 0),
    TWO_TO_TWO("2 → 2 (وش وضهر كامل)", true, 1)
}

enum class PaperTray(val label: String, val pjlValue: String) {
    AUTO("تلقائي (Auto)", "AUTO"),
    TRAY_1("الدرج 1 (Tray 1)", "TRAY1"),
    TRAY_2("الدرج 2 (Tray 2)", "TRAY2"),
    TRAY_3("الدرج 3 (Tray 3)", "TRAY3"),
    TRAY_4("الدرج 4 (Tray 4)", "TRAY4"),
    BYPASS("التغذية اليدوية (Bypass / MP)", "MANUAL")
}

enum class PaperSizeOption(
    val label: String,
    val widthMm: Float,
    val heightMm: Float,
    val pjlName: String,
    val ippMedia: String
) {
    A4("A4 (21×29.7 سم)", 210f, 297f, "A4", "iso_a4_210x297mm"),
    A3("A3 (29.7×42 سم)", 297f, 420f, "A3", "iso_a3_297x420mm"),
    SRA3("SRA3 (32×45 سم)", 320f, 450f, "SRA3", "iso_sra3_320x450mm"),
    SUPER_32X48("32×48 سم (Super A3)", 320f, 480f, "CUSTOM", "custom_32x48cm_320x480mm"),
    A5("A5 (14.8×21 سم)", 148f, 210f, "A5", "iso_a5_148x210mm"),
    LETTER("Letter (21.6×27.9 سم)", 215.9f, 279.4f, "LETTER", "na_letter_8.5x11in"),
    LEGAL("Legal (21.6×35.6 سم)", 215.9f, 355.6f, "LEGAL", "na_legal_8.5x14in"),
    CUSTOM("مقاس مخصص (Custom Size)", 210f, 297f, "CUSTOM", "custom")
}

enum class PictureSizeOption(val label: String, val widthMm: Float, val heightMm: Float) {
    FIT_PAGE("ملائمة الورقة (Fit to page)", 0f, 0f),
    ORIGINAL("الحجم الأصلي (Original)", -1f, -1f),
    CM_9X13("9×13 سم (3½\"×5\")", 90f, 130f),
    CM_10X15("10×15 سم (4\"×6\")", 100f, 150f),
    CM_13X18("13×18 سم (5\"×7\")", 130f, 180f),
    CM_20X25("20×25 سم (8\"×10\")", 200f, 250f),
    CM_20X30("20×30 سم (8\"×12\")", 200f, 300f),
    CM_28X36("28×36 سم (11\"×14\")", 280f, 360f),
    CM_32X48("32×48 سم", 320f, 480f)
}

enum class PageMarginOption(val label: String, val mm: Float) {
    NONE("بدون هوامش (0 مم)", 0f),
    NARROW("ضيق (5 مم)", 5f),
    NORMAL("عادي (10 مم)", 10f),
    WIDE("واسع (18 مم)", 18f)
}

enum class OrientationOption(val label: String) {
    AUTO("تلقائي (Auto)"),
    PORTRAIT("رأسي (Portrait)"),
    LANDSCAPE("أفقي (Landscape)")
}

enum class ColorModeOption(val label: String) {
    COLOR("ألوان (Color)"),
    GRAYSCALE("رمادي (Grayscale)"),
    MONOCHROME("أبيض وأسود (B&W)")
}

enum class DuplexOption(val label: String, val code: Int) {
    NONE("وجه واحد (One-sided)", 0),
    LONG_EDGE("وش وضهر - حافة طويلة", 1),
    SHORT_EDGE("وش وضهر - حافة قصيرة", 2)
}

enum class PageFilterOption(val label: String) {
    ALL("كل الصفحات (All)"),
    RANGE("نطاق مخصص (Range)"),
    ODD("فردية فقط (Odd)"),
    EVEN("زوجية فقط (Even)")
}

data class PrinterConfig(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int = 9100,
    val protocol: PrintProtocol = PrintProtocol.RAW_9100_NO_PJL,
    val brand: PrinterBrand = PrinterBrand.XEROX,
    val profile: PrinterProfile = PrinterProfile.XEROX_ALTALINK,
    val ippPath: String = "/ipp/print",
    val defaultTray: PaperTray = PaperTray.AUTO,
    val userCode: String = "",
    val isDefault: Boolean = false
)

data class PrintPreset(
    val id: String,
    val name: String,
    val paperSize: PaperSizeOption = PaperSizeOption.A4,
    val customWidthMm: Float = 320f,
    val customHeightMm: Float = 480f,
    val pictureSize: PictureSizeOption = PictureSizeOption.FIT_PAGE,
    val nUp: Int = 1,
    val margin: PageMarginOption = PageMarginOption.NARROW,
    val orientation: OrientationOption = OrientationOption.AUTO,
    val colorMode: ColorModeOption = ColorModeOption.COLOR,
    val duplex: DuplexOption = DuplexOption.NONE,
    val tray: PaperTray = PaperTray.AUTO,
    val printDpi: Int = 300
)

data class JobLogEntry(
    val id: String,
    val type: String, // "PRINT", "SCAN", "COPY"
    val deviceName: String,
    val detail: String,
    val success: Boolean,
    val timestampMs: Long = System.currentTimeMillis()
)

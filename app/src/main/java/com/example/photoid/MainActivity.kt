suspend fun replaceBackground(bmp: Bitmap): Bitmap {
    val opts = SelfieSegmenterOptions.Builder()
        .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
        .enableRawSizeMask()
        .build()
    val segmenter = Segmentation.getClient(opts)
    val mask: SegmentationMask? = suspendCancellableCoroutine<SegmentationMask?> { c ->
        segmenter.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { c.resume(it) }
            .addOnFailureListener { c.resume(null) }
    }
    if (mask == null) return bmp
    return withContext(Dispatchers.Default) {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val buf = mask.buffer
        buf.rewind()
        val mw = mask.width
        val mh = mask.height
        val conf = FloatArray(mw * mh) { buf.get() }
        for (y in 0 until h) for (x in 0 until w) {
            val a = conf[(y * mh / h) * mw + (x * mw / w)].coerceIn(0f, 1f)
            val p = px[y * w + x]
            val r = (AColor.red(p) * a + AColor.red(BLUE) * (1 - a)).toInt()
            val g = (AColor.green(p) * a + AColor.green(BLUE) * (1 - a)).toInt()
            val b = (AColor.blue(p) * a + AColor.blue(BLUE) * (1 - a)).toInt()
            px[y * w + x] = AColor.rgb(r, g, b)
        }
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}

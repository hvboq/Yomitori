package tachiyomi.core.common.util.system

internal object TallImageSplitCalculator {

    fun calculatePartCount(imageHeight: Int, optimalImageHeight: Int): Int {
        require(imageHeight > 0) { "imageHeight must be positive" }
        require(optimalImageHeight > 0) { "optimalImageHeight must be positive" }
        // -1 so it doesn't try to split when imageHeight = optimalImageHeight
        return (imageHeight - 1) / optimalImageHeight + 1
    }

    fun tallPartCount(imageWidth: Int, imageHeight: Int, optimalImageHeight: Int): Int {
        require(imageWidth > 0) { "imageWidth must be positive" }
        if (imageHeight <= imageWidth.toLong() * 3) return 1
        return calculatePartCount(imageHeight, optimalImageHeight)
    }
}

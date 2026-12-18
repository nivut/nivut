package org.nivut.app.ui

/**
 * Bidirectional-text helpers.
 *
 * Package names, version strings, URLs and numeric codes must keep their left-to-right
 * order when they are embedded in Hebrew (right-to-left) text. Wrapping them in a
 * Left-to-Right Isolate (U+2066 ... U+2069) keeps them intact without affecting the
 * surrounding text.
 */
private const val LRI = "\u2066"
private const val PDI = "\u2069"

/** Returns [this] wrapped in an LTR isolate so it renders correctly inside RTL text. */
fun String.ltr(): String = if (isEmpty()) this else "$LRI$this$PDI"

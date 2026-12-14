package com.example.agyandroid.compose

/**
 * Source-shape gates in this package match multi-line snippets written
 * with plain "\n". A Windows checkout with core.autocrlf materializes the
 * sources as CRLF, so every such gate must normalize before matching —
 * otherwise the result depends on which machine checked the tree out.
 */
internal fun String.normalizeNewlines(): String =
    if (indexOf('\r') < 0) this else replace("\r\n", "\n").replace('\r', '\n')

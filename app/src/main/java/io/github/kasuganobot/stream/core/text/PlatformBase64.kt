package io.github.kasuganobot.stream.core.text

import kotlin.io.encoding.Base64

// java.util.Base64 is missing on Android 6 and 7. The platform APIs accept padded and
// unpadded input. Standard outbound payloads keep '=', URL query tokens omit it.
internal val standardBase64 = Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
internal val urlBase64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

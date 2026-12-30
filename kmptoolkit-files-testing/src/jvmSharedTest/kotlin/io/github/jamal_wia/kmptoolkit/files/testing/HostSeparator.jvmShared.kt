package io.github.jamal_wia.kmptoolkit.files.testing

import java.io.File

// path-hygiene-ignore: PH1 this is the host detection itself: the JVM's own separator character decides the path syntax
internal actual val hostSeparator: Char = File.separatorChar

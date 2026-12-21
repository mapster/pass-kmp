package no.rosbach.pass

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform

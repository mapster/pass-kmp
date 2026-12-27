package no.rosbach.pass.test

import kotlin.reflect.KFunction1

/**
 * Fails by throwing. [name] is that of the function. With [isOutside], it runs in another process than the app, so that
 * it goes on when the app ends. It then finds nothing of the app in its own memory.
 */
class SelfTestFunction(private val function: KFunction1<TestPhone, Unit>, val isOutside: Boolean = false) {
    val name: String get() = function.name

    fun run(phone: TestPhone) = function(phone)
}

/**
 * All self-tests, in the order they run in. To add one, write a function of [TestPhone], and name it here. Android
 * takes spaces in its name, but no commas.
 */
val selfTests: List<SelfTestFunction> = listOf(
    SelfTestFunction(TestPhone::`it sets up and shows an entry`),
    SelfTestFunction(TestPhone::`nothing of ours is offered to autofill`),
    SelfTestFunction(TestPhone::`a failure is logged without its message`),
    SelfTestFunction(TestPhone::`what libraries log goes nowhere`),
    SelfTestFunction(TestPhone::`Quit ends the app with the PIN and what was copied`, isOutside = true),
    SelfTestFunction(TestPhone::`a start that failed is tried again after Quit`, isOutside = true),
)

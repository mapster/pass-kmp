package no.rosbach.pass.test

import kotlin.reflect.KFunction1

/** Fails by throwing. [name] is that of the function. */
class SelfTestFunction(private val function: KFunction1<TestPhone, Unit>) {
    val name: String get() = function.name

    fun run(phone: TestPhone) = function(phone)
}

/** All self-tests, in the order they run in. To add one, write a function of [TestPhone], and name it here. */
val selfTests: List<SelfTestFunction> = listOf(
    TestPhone::`it sets up and shows an entry`,
    TestPhone::`nothing of ours is offered to autofill`,
    TestPhone::`a failure is logged without its message`,
).map(::SelfTestFunction)

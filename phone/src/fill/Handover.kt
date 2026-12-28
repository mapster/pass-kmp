package no.rosbach.pass.phone.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import no.rosbach.pass.app.fill.TypedLogin
import no.rosbach.pass.app.fill.TypedLogins
import no.rosbach.pass.phone.TimeWithSleep
import kotlin.time.Clock

/**
 * What was typed in a form, on its way from [PassAutofillService] to [SaveActivity], in memory. The intent between them
 * goes through Android and the other app, so it only has a number. Each is taken once, and wiped after a minute.
 */
internal object Handover {
    private val logins = TypedLogins(Clock.System, CoroutineScope(SupervisorJob() + Dispatchers.Default), TimeWithSleep)

    /** Takes over [login]. */
    fun put(login: TypedLogin): Int = logins.put(login)

    /** Gives it to the caller, who wipes it. Null when there is none, or not any more. */
    fun take(number: Int): TypedLogin? = logins.take(number)

    /** For when the phone wakes up, see [TypedLogins.clearIfDue]. */
    fun clearIfDue() = logins.clearIfDue()
}

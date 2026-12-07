package com.antivocale.app.di

import javax.inject.Qualifier

/**
 * Qualifies the IO [kotlinx.coroutines.CoroutineDispatcher] a class's IO hops
 * run on (TASK-1147). Current consumer: LogsViewModel, whose intake family's
 * suites synchronized post-dialog waits on real pool dispatch latency and
 * reddened at the 30s wall ceiling on the saturated 2-vCPU CI runner (the
 * TASK-960 slow-runner flake recidivating 2026-12-07); injection lets a suite
 * drive those hops on a dispatcher it controls while production stays on
 * `Dispatchers.IO` unchanged.
 *
 * Convention note: this qualified shape is the going-forward form for
 * Hilt-constructed classes (Dagger cannot use Kotlin defaults, so an
 * @Inject constructor needs the binding). Hand-provided classes keep the
 * older shape used by ShareTargetManager/ShortcutIconStore: a plain
 * constructor default `ioDispatcher = Dispatchers.IO` fed by an @Provides
 * method that simply omits the parameter. Same concern, two legal shapes,
 * split on who constructs the object.
 *
 * Scope discipline: this qualifies a DISPATCHER, never a scope. The
 * process-lifetime scope stays [ApplicationScope] (no dispatcher of its
 * own); a launch site combines the two, e.g. `appScope.launch(ioDispatcher)`.
 */
@Qualifier
@Retention(AnnotationRetention.RUNTIME)
annotation class IoDispatcher

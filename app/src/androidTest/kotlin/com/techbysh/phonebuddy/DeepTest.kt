package com.techbysh.phonebuddy

/**
 * Marks long device tests (soak, 50-prompt planner sets, refine rounds, multi-image edits).
 * Quick run skips them: `-e notAnnotation com.techbysh.phonebuddy.DeepTest` (see docs/TESTING.md).
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class DeepTest

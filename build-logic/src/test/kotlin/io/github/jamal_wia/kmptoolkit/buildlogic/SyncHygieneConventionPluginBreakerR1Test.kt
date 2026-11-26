package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Breaker round 1 of group sync-0 (ticket 7.0.0): `kmptoolkit.synchygiene` applied by id to a host that
 * applies no other plugin (the `smoke-*` shape, ruling correction 7) must still put `checkSyncHygiene`
 * inside the repository gate `./gradlew build` (CLAUDE.md section 6), as the task's KDoc promises:
 * "attached to `check`, so it runs inside `./gradlew build`".
 */
class SyncHygieneConventionPluginBreakerR1Test {

    @Test
    fun `a host with no other plugin gets checkSyncHygiene inside check and build`() {
        val project: Project = ProjectBuilder.builder().build()
        project.pluginManager.apply(SyncHygieneConventionPlugin::class.java)

        assertNotNull(project.tasks.findByName("checkSyncHygiene"))
        val check: Task? = project.tasks.findByName("check")
        assertNotNull(check, "no `check` task: `./gradlew build` never runs checkSyncHygiene on this host")
        val build: Task? = project.tasks.findByName("build")
        assertNotNull(build, "no `build` task: `./gradlew build` never runs checkSyncHygiene on this host")
        val checkDeps: Set<String> = check.taskDependencies.getDependencies(check).map { it.name }.toSet()
        assertTrue("checkSyncHygiene" in checkDeps, "check depends on $checkDeps")
    }
}

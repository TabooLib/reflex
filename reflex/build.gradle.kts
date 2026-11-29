dependencies {
    implementation(project(":analyser"))
    testImplementation("org.ow2.asm:asm:9.6")
    testImplementation("org.ow2.asm:asm-util:9.6")
    testImplementation("org.ow2.asm:asm-commons:9.6")
    testImplementation(kotlin("test"))
}

tasks.register<JavaExec>("bench") {
    group = "verification"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("org.tabooproject.reflex.ReflexBenchKt")
    jvmArgs("-Xms256m", "-Xmx256m")
}
dependencies {
    implementation("io.netty:netty-common:${Versions.nettyVersion}")
    implementation("com.google.code.gson:gson:2.10")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
}
tasks.test { useJUnitPlatform() }

// Operator-run wall-clock study. This is deliberately separate from the fast unit tests.
tasks.register<JavaExec>("outageStudy") {
    group = "verification"
    description = "Exercise an offline EIRS instance against a loopback fixture for 5 to 1440 minutes."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("cnkd.next.eirs.OutageStudy")
    maxHeapSize = "96m"
    systemProperty("file.encoding", "UTF-8")
}

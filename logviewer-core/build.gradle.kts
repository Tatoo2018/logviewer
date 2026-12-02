import org.gradle.api.tasks.javadoc.Javadoc
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.external.javadoc.StandardJavadocDocletOptions

plugins {
    `java-library`
}

version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}


// Javadoc の設定
tasks.withType<Javadoc>().configureEach {
    options.encoding = "UTF-8"

    (options as StandardJavadocDocletOptions).apply {
        charSet = "UTF-8"
        docEncoding = "UTF-8"
    }
}

// Javadoc を JAR として配布
java {
    withJavadocJar()
}

// Javadoc HTML の出力先
tasks.named<Javadoc>("javadoc") {
    destinationDir = layout.buildDirectory
        .dir("docs/javadoc")
        .get()
        .asFile
}

plugins {
    id("java")
    id("war")
    id("application")
}

version = "0.0.1-SNAPSHOT"
val tomcatVersion = "11.0.29"
val jacksonVersion = "3.1.9"
val luceneVersion = "9.12.3"

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    implementation(project(":logviewer-core"))
    implementation("org.apache.tomcat.embed:tomcat-embed-core:${tomcatVersion}")
    implementation("tools.jackson.core:jackson-databind:${jacksonVersion}")

    implementation("org.apache.lucene:lucene-core:${luceneVersion}")
    implementation("org.apache.lucene:lucene-analysis-common:${luceneVersion}")
    implementation("org.apache.lucene:lucene-analysis-kuromoji:${luceneVersion}")
    implementation("org.apache.lucene:lucene-queryparser:${luceneVersion}")

    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("com.logviewer.EmbeddedTomcatMain")
}

tasks.named<Copy>("processResources") {
    from("src/main/webapp") {
        include("index.html")
        into("com/logviewer/webapp")
    }
}

tasks.test {
    useJUnitPlatform()
}
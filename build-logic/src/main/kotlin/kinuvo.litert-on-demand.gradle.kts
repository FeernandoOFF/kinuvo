// The on-device model engine downloads its JNI library on first use, so shipped classpaths carry litertlm-jvm without
// its ~380 MB of platform libraries.
plugins {
    java
}

val jniStripped = Attribute.of("kinuvo.litert-jni-stripped", Boolean::class.javaObjectType)

dependencies {
    attributesSchema { attribute(jniStripped) }
    artifactTypes.getByName("jar") { attributes.attribute(jniStripped, false) }
    registerTransform(StripLitertJni::class) {
        from.attribute(jniStripped, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
        to.attribute(jniStripped, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
    }
}

configurations.matching { it.isCanBeResolved && (it.name == "runtimeClasspath" || it.name.endsWith("RuntimeClasspath")) }.configureEach {
    attributes.attribute(jniStripped, true)
}

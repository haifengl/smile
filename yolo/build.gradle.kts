// SMILE YOLO is AGPL-3.0 only (see LICENSE). Modules that are not AGPL, such as
// studio, must not depend on it.
plugins {
    id("buildlogic.java-library-conventions")
}

dependencies {
    api(project(":deep"))
}

tasks.withType<Test>().all {
    environment("PYTORCH_ENABLE_MPS_FALLBACK", "1")
}

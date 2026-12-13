// 임베딩 어댑터: 미리 계산한 CLIP 벡터(out/backend/image_emb.f32)를 메모리에 올려 유사도를 계산한다
// 회원 취향(SPiKE)은 SPiKE 추천 서버(MCP over HTTP)에서 받는다. HTTP 는 Spring RestClient, JSON 은 Jackson 3
plugins {
    id("interior.spring")
}

dependencies {
    implementation(project(":core:application"))
    implementation("org.springframework:spring-web")
    implementation("org.springframework.boot:spring-boot")
    implementation("org.apache.commons:commons-csv:1.14.0")
    implementation("tools.jackson.module:jackson-module-kotlin")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

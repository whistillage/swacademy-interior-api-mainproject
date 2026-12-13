package com.swacademy.interior.recommendation.adapter.out.embedding

import com.swacademy.interior.recommendation.application.port.out.ImageSimilarityPort
import com.swacademy.interior.recommendation.domain.ProductId
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * 미리 계산한 CLIP 이미지 임베딩으로 코사인 유사도를 구한다.
 * 벡터는 정규화되어 있어서 내적이 곧 코사인 유사도다.
 *
 * 2.4만 개 × 512차원(약 50MB)은 메모리에 올려도 충분하다.
 * 상품이 크게 늘어나면 PostgreSQL pgvector로 옮긴다 (포트 뒤라 이 어댑터만 교체).
 */
@Component
class InMemoryImageSimilarityAdapter(
    properties: EmbeddingProperties,
) : ImageSimilarityPort {
    private val log = LoggerFactory.getLogger(javaClass)
    private val store: EmbeddingStore? = properties.dir?.takeIf { it.isNotBlank() }
        ?.let { EmbeddingStore.load(Path.of(it), properties.dim) }

    init {
        if (store == null) log.warn("interior.embedding.dir 이 없어 이미지 유사도 없이 추천합니다")
        else log.info("이미지 임베딩 {}개 로드 ({}차원)", store.size, properties.dim)
    }

    override fun similarities(anchorId: ProductId, candidateIds: List<ProductId>): Map<ProductId, Double> {
        val s = store ?: return emptyMap()
        val anchor = s.rowOf(anchorId) ?: return emptyMap()
        return candidateIds.mapNotNull { id -> s.rowOf(id)?.let { id to s.dot(anchor, it) } }.toMap()
    }

    override fun similaritiesTo(vector: FloatArray, candidateIds: List<ProductId>): Map<ProductId, Double> {
        val s = store ?: return emptyMap()
        if (vector.size != s.dim) {
            log.warn("벡터 차원이 다릅니다 (받은 {}, 상품 임베딩 {}). 이미지 유사도 없이 추천합니다", vector.size, s.dim)
            return emptyMap()
        }
        val norm = kotlin.math.sqrt(vector.sumOf { (it * it).toDouble() }).takeIf { it > 0 } ?: return emptyMap()
        return candidateIds.mapNotNull { id -> s.rowOf(id)?.let { id to s.dotWith(vector, it) / norm } }.toMap()
    }
}

/** 행 우선 float32 벡터 묶음 + 상품 ID → 행 번호 */
class EmbeddingStore(
    private val vectors: FloatArray,
    val dim: Int,
    private val rowById: Map<ProductId, Int>,
) {
    val size: Int get() = rowById.size

    fun rowOf(id: ProductId): Int? = rowById[id]

    fun dot(a: Int, b: Int): Double {
        var sum = 0.0
        val offA = a * dim
        val offB = b * dim
        for (i in 0 until dim) sum += vectors[offA + i] * vectors[offB + i]
        return sum
    }

    /** 밖에서 온 벡터와 row번째 상품 벡터의 내적 */
    fun dotWith(vector: FloatArray, row: Int): Double {
        var sum = 0.0
        val off = row * dim
        for (i in 0 until dim) sum += vector[i] * vectors[off + i]
        return sum
    }

    companion object {
        /** 이미지 임베딩 (export_backend.py 결과, 이미 정규화됨) */
        fun load(dir: Path, dim: Int, vectorsFile: String = "image_emb.f32", idsFile: String = "image_emb_ids.txt"): EmbeddingStore {
            val ids = Files.readAllLines(dir.resolve(idsFile)).filter { it.isNotBlank() }
            val vectors = FileChannel.open(dir.resolve(vectorsFile), StandardOpenOption.READ).use { ch ->
                val buffer = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray((ch.size() / 4).toInt()).also { buffer.asFloatBuffer().get(it) }
            }
            require(vectors.size == ids.size * dim) {
                "임베딩 크기가 맞지 않습니다: 벡터 ${vectors.size}개 값, ID ${ids.size}개 × $dim"
            }
            return EmbeddingStore(vectors, dim, ids.withIndex().associate { (i, id) -> ProductId(id) to i })
        }
    }
}

@ConfigurationProperties(prefix = "interior.embedding")
data class EmbeddingProperties(
    val dir: String? = null,
    val dim: Int = 512,
)

@Configuration
@EnableConfigurationProperties(EmbeddingProperties::class)
class EmbeddingConfig

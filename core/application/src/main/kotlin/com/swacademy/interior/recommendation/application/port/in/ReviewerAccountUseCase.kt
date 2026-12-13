package com.swacademy.interior.recommendation.application.port.`in`

import com.swacademy.interior.recommendation.domain.ReviewerKey

/**
 * 시연 회원의 취향: 학습 데이터 리뷰어 한 명을 회원 한 명에 연결해 두면, 그 회원이 (보통 이메일 로그인으로) 들어왔을 때
 * 첫 화면에서 모델(SPiKE 사용자 벡터)이 그 사람에게 추천하는 상품과 그 사람이 리뷰한 상품을 본다
 */
interface ReviewerAccountUseCase {
    /**
     * 회원에 리뷰어를 연결한다 (여러 번 불러도 같다). 체험 데이터에 없는 리뷰어면 RecommendationException.ReviewerNotFound,
     * 그 리뷰어가 이미 다른 회원에 연결돼 있거나 이 회원이 다른 리뷰어에 연결돼 있으면 IllegalStateException
     */
    fun link(memberId: String, reviewer: ReviewerKey)

    /** 연결된 회원이면 그 리뷰어의 리뷰·추천, 아니면 null */
    fun tasteOf(memberId: String, limit: Int = 24): ReviewerExploration?

    /**
     * 마이페이지의 구매 기록·내 리뷰: 연결된 리뷰어가 남긴 리뷰를 최근 순으로 (카탈로그에 없는 상품은 뺀다).
     * 학습 데이터는 "산 상품에 남긴 리뷰"라 시연 회원에게는 이것이 곧 구매 기록이다. 연결이 없으면 빈 목록
     */
    fun reviewsOf(memberId: String): List<ReviewedProduct>

    /** 회원에 연결된 리뷰어 (모델 + 학습 데이터의 사용자 ID). 연결이 없거나 데이터에서 빠졌으면 null */
    fun reviewerOf(memberId: String): ReviewerKey? = null
}

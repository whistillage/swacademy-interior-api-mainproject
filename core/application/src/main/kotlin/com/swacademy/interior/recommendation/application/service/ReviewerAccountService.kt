package com.swacademy.interior.recommendation.application.service

import com.swacademy.interior.recommendation.application.port.`in`.ExploreReviewerQuery
import com.swacademy.interior.recommendation.application.port.`in`.ExploreReviewersUseCase
import com.swacademy.interior.recommendation.application.port.`in`.ReviewerAccountUseCase
import com.swacademy.interior.recommendation.application.port.`in`.ReviewedProduct
import com.swacademy.interior.recommendation.application.port.`in`.ReviewerExploration
import com.swacademy.interior.recommendation.application.port.out.ProductRepository
import com.swacademy.interior.recommendation.application.port.out.ProductReviewQueryPort
import com.swacademy.interior.recommendation.application.port.out.ReviewerAccountRepository
import com.swacademy.interior.recommendation.application.port.out.ReviewerDirectoryPort
import com.swacademy.interior.recommendation.domain.RecommendationException
import com.swacademy.interior.recommendation.domain.ReviewerAccount
import com.swacademy.interior.recommendation.domain.ReviewerKey
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** 리뷰·추천을 모으는 일은 ExploreReviewersUseCase 에 맡기고, 여기서는 회원과 리뷰어를 잇기만 한다 */
@Service
@Transactional
class ReviewerAccountService(
    private val directory: ReviewerDirectoryPort,
    private val accounts: ReviewerAccountRepository,
    private val explore: ExploreReviewersUseCase,
    private val products: ProductRepository,
    private val productReviews: ProductReviewQueryPort,
) : ReviewerAccountUseCase {

    override fun link(memberId: String, reviewer: ReviewerKey) {
        if (!exists(reviewer)) throw RecommendationException.ReviewerNotFound(reviewer.reviewerId)
        val mine = accounts.findByMemberId(memberId)
        if (mine != null) {
            check(mine.isSameReviewer(reviewer)) { "이 회원은 이미 다른 리뷰어(${mine.reviewer.reviewerId})에 연결돼 있습니다" }
            return
        }
        check(accounts.findByReviewer(reviewer) == null) { "리뷰어 ${reviewer.reviewerId} 는 이미 다른 회원에 연결돼 있습니다" }
        accounts.save(ReviewerAccount.link(memberId, reviewer))
    }

    /** 연결이 없거나, 체험 데이터가 꺼졌거나, 그 리뷰어가 데이터에서 빠졌으면 null */
    @Transactional(readOnly = true)
    override fun tasteOf(memberId: String, limit: Int): ReviewerExploration? {
        val account = accounts.findByMemberId(memberId) ?: return null
        if (!exists(account.reviewer)) return null
        return explore.explore(ExploreReviewerQuery(account.reviewer.model, account.reviewer.reviewerId, limit, diversify = true))
    }

    @Transactional(readOnly = true)
    override fun reviewsOf(memberId: String): List<ReviewedProduct> {
        val account = accounts.findByMemberId(memberId) ?: return emptyList()
        if (!exists(account.reviewer)) return emptyList()
        val reviews = directory.reviewsOf(account.reviewer.model, account.reviewer.reviewerId)
        val byId = products.findAllByIds(reviews.map { it.itemId }.toSet()).associateBy { it.id }
        val bodies = productReviews.bodiesOf(account.reviewer.reviewerId, byId.keys)
        val hidden = productReviews.hiddenItemIds(memberId)
        return reviews.sortedByDescending { it.reviewedAt }.mapNotNull { review ->
            byId[review.itemId]?.let { ReviewedProduct(it, review, bodies[review.itemId], review.itemId in hidden) }
        }
    }

    @Transactional(readOnly = true)
    override fun reviewerOf(memberId: String): ReviewerKey? =
        accounts.findByMemberId(memberId)?.reviewer?.takeIf(::exists)

    private fun exists(reviewer: ReviewerKey): Boolean =
        directory.isEnabled() && directory.summary(reviewer.model, reviewer.reviewerId) != null
}

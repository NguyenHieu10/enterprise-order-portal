package com.enterprise.portal.repository.mongo;

import com.enterprise.portal.dto.response.AuditActionSummary;
import com.enterprise.portal.dto.response.AuditRoleSummary;
import com.enterprise.portal.entity.mongo.OrderAuditLog;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Repository;

/**
 * {@link MongoTemplate}-backed Aggregation Pipeline implementation for {@link OrderAuditLogRepositoryCustom}.
 */
@Repository
@RequiredArgsConstructor
public class OrderAuditLogRepositoryImpl implements OrderAuditLogRepositoryCustom {

    private final MongoTemplate mongoTemplate;

    @Override
    public List<AuditActionSummary> summarizeByAction(Instant from, Instant to) {
        List<AggregationOperation> stages = new ArrayList<>();
        // Đặt $match sớm nhất để thu gọn tập dữ liệu trước khi $group trong bộ nhớ MongoDB
        Criteria timeCriteria = buildTimeRangeCriteria(from, to);
        if (timeCriteria != null) {
            stages.add(Aggregation.match(timeCriteria));
        }
        stages.add(Aggregation.group("action")
                .count().as("count")
                .max("createdAt").as("latestOccurredAt"));
        stages.add(Aggregation.project("count", "latestOccurredAt")
                .and("_id").as("action")
                .andExclude("_id"));
        stages.add(Aggregation.sort(Sort.by(Sort.Order.desc("count"), Sort.Order.asc("action"))));

        Aggregation aggregation = Aggregation.newAggregation(stages);
        return mongoTemplate.aggregate(aggregation, OrderAuditLog.class, AuditActionSummary.class)
                .getMappedResults();
    }

    @Override
    public List<AuditRoleSummary> summarizeByActorRole(Instant from, Instant to) {
        List<AggregationOperation> stages = new ArrayList<>();
        Criteria roleNotNull = Criteria.where("actorRole").ne(null);
        Criteria timeCriteria = buildTimeRangeCriteria(from, to);
        Criteria combined = timeCriteria != null
                ? new Criteria().andOperator(timeCriteria, roleNotNull)
                : roleNotNull;

        stages.add(Aggregation.match(combined));
        stages.add(Aggregation.group("actorRole")
                .count().as("count"));
        stages.add(Aggregation.project("count")
                .and("_id").as("actorRole")
                .andExclude("_id"));
        stages.add(Aggregation.sort(Sort.by(Sort.Order.desc("count"), Sort.Order.asc("actorRole"))));

        Aggregation aggregation = Aggregation.newAggregation(stages);
        return mongoTemplate.aggregate(aggregation, OrderAuditLog.class, AuditRoleSummary.class)
                .getMappedResults();
    }

    private static Criteria buildTimeRangeCriteria(Instant from, Instant to) {
        if (from != null && to != null) {
            return Criteria.where("createdAt").gte(from).lte(to);
        }
        if (from != null) {
            return Criteria.where("createdAt").gte(from);
        }
        if (to != null) {
            return Criteria.where("createdAt").lte(to);
        }
        return null;
    }
}

package com.acme.shop.aws

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.health.HealthStatus
import io.micronaut.management.health.indicator.HealthIndicator
import io.micronaut.management.health.indicator.HealthResult
import jakarta.inject.Singleton
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest

/** DynamoDB 连通性探针：GET /health 时随其它指示器一起返回。 */
@CompileStatic
@Singleton
@Requires(beans = DynamoDbEnhancedClient)
@Requires(property = 'shop.cart.backend', value = 'dynamo')
class DynamoHealthIndicator implements HealthIndicator {

    private final DynamoDbEnhancedClient client
    private final String tableName

    DynamoHealthIndicator(DynamoDbEnhancedClient client,
                          @io.micronaut.context.annotation.Value('${shop.cart.table:shop-cart}') String tableName) {
        this.client = client
        this.tableName = tableName
    }

    @Override
    Publisher<HealthResult> getResult() {
        Mono.fromCallable {
            client.dynamoDbClient().describeTable(DescribeTableRequest.builder().tableName(tableName).build())
            HealthResult.builder('dynamo', HealthStatus.UP)
                .details([table: tableName])
                .build()
        }.onErrorReturn(HealthResult.builder('dynamo', HealthStatus.DOWN).build())
    }
}

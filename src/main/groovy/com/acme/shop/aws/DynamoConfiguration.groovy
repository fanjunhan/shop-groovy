package com.acme.shop.aws

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Bean
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveSpecification

/**
 * DynamoDB Bean 装配：底层 DynamoDbClient 由 micronaut-aws-sdk-v2 自动创建
 * （区域/凭证走 micronaut-aws-common 的 provider 链，ECS 上即 Task Role / IRSA）。
 * 这里只补 Enhanced Client 与开发期建表。
 */
@CompileStatic
@Factory
@Requires(beans = DynamoDbClient)
class DynamoConfiguration {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DynamoConfiguration)

    @Bean
    @Singleton
    DynamoDbEnhancedClient enhancedClient(DynamoDbClient client) {
        DynamoDbEnhancedClient.builder().dynamoDbClient(client).build()
    }

    @Bean
    @Singleton
    @Requires(property = 'shop.dynamo.auto-create', value = 'true')
    DynamoTableInitializer tableInitializer(
        DynamoDbClient client,
        @Value('${shop.cart.table:shop-cart}') String cartTable,
        @Value('${shop.idempotency.table:shop-idempotency}') String idemTable) {
        new DynamoTableInitializer(client, cartTable, idemTable)
    }
}

/** 开发/集成测试期建表 + 开 TTL；生产由 CDK/Terraform 管理，auto-create=false。 */
@CompileStatic
class DynamoTableInitializer {

    private final DynamoDbClient client
    private final String cartTable
    private final String idemTable

    DynamoTableInitializer(DynamoDbClient client, String cartTable, String idemTable) {
        this.client = client
        this.cartTable = cartTable
        this.idemTable = idemTable
        ensureCart()
        ensureIdem()
    }

    private void ensureCart() {
        if (exists(cartTable)) return
        client.createTable(CreateTableRequest.builder()
            .tableName(cartTable)
            .attributeDefinitions(
                AttributeDefinition.builder().attributeName('pk').attributeType(ScalarAttributeType.S).build(),
                AttributeDefinition.builder().attributeName('sk').attributeType(ScalarAttributeType.S).build())
            .keySchema(
                KeySchemaElement.builder().attributeName('pk').keyType(KeyType.HASH).build(),
                KeySchemaElement.builder().attributeName('sk').keyType(KeyType.RANGE).build())
            .provisionedThroughput(ProvisionedThroughput.builder().readCapacityUnits(5L).writeCapacityUnits(5L).build())
            .build())
        enableTtl(cartTable)
        LOG.info('created dynamo table {}', cartTable)
    }

    private void ensureIdem() {
        if (exists(idemTable)) return
        client.createTable(CreateTableRequest.builder()
            .tableName(idemTable)
            .attributeDefinitions(
                AttributeDefinition.builder().attributeName('pk').attributeType(ScalarAttributeType.S).build())
            .keySchema(
                KeySchemaElement.builder().attributeName('pk').keyType(KeyType.HASH).build())
            .provisionedThroughput(ProvisionedThroughput.builder().readCapacityUnits(5L).writeCapacityUnits(5L).build())
            .build())
        enableTtl(idemTable)
        LOG.info('created dynamo table {}', idemTable)
    }

    private boolean exists(String name) {
        try {
            client.describeTable { it.tableName(name) }
            true
        } catch (Exception e) {
            false
        }
    }

    private void enableTtl(String name) {
        try {
            client.updateTimeToLive { b ->
                b.tableName(name)
                 .timeToLiveSpecification(TimeToLiveSpecification.builder()
                     .enabled(true).attributeName('expireAt').build())
            }
        } catch (Exception e) {
            LOG.debug('ttl setup skipped for {}: {}', name, e.message)
        }
    }
}

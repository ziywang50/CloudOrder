### Phase 1: Basic Microservices (Week 1-2)
**Implemented**:
-  CustomerService (authentication)
-  ProductService (catalog)
-  OrderService (order processing)
-  Eureka service discovery
-  OpenFeign inter-service communication

> **Since then:** Eureka is disabled in the `prod` profile (services use AWS private DNS),
> and the order service's Feign clients are no longer called.

**AWS Deployment** (See hw9 for details):
- ECS Fargate containers
- RDS PostgreSQL
- Application Load Balancer
- Terraform IaC
- Validated Simple APIs

**Milestone**: Successfully deployed to AWS, validated cloud deployment

---

### Phase 2: Architecture Enhancement (Week 3-4)
**Realized Limitations**:
- Single database bottleneck
- Read queries slow (JOINs on large datasets)
- No clear transaction boundaries

**Architectural Decisions**:
1. **Split Order service → OrderCommand + OrderQuery**
    - Reason: CQRS pattern for read scalability
    - Trade-off: Eventual consistency

2. **Separate Write DB and Read DB**
    - Write: Normalized PostgreSQL (ACID)
    - Read: Denormalized PostgreSQL (no JOINs)
    - Sync: Kafka events

3. **Add CartService**
    - Reason: Redis for session management
    - Trade-off: Additional service complexity
---

### Phase 3: Saga Pattern (Week 5-6)
**Problem Identified**:
- Distributed transactions (Order → Stock deduction)
- No 2PC available in microservices
- Need rollback on failure

**Solution: Saga Orchestration**
- OrderCommandService as orchestrator
- Kafka for async coordination
- Compensation logic for rollback

**Implementation Steps**:
1. Create event types:
    - `StockDeductionRequest`
    - `StockDeductionSuccess`
    - `StockDeductionFailed`
    - `OrderConfirmedEvent`
    - `OrderCancelledEvent`

2. Implement listeners:
    - ProductService: `StockDeductionListener`
    - OrderCommandService: Success/Failed handlers
    - OrderQueryService: `OrderEventListener`

3. Add compensation:
    - `rollbackStock()` in ProductService (`StockDeductionListener`)
    - `cancelOrder()` in OrderCommandService

**Challenges**:
- Kafka consumer group configuration
    - Fixed: `auto.offset.reset=earliest`
- Idempotency handling
    - Stock deduction: order ID as deduplication key (Redis, 24h)
    - Order creation: optional client-supplied idempotency key
    - Flash-sale orders: reservation ID as deduplication key

---

### Phase 4: Product CQRS (Week 5-6)
**Enhancement**: Polyglot persistence

**Implementation**:
- Write model: DynamoDB (atomic conditional stock updates; version attribute on full saves)
- Read model: Elasticsearch (search optimization; Amazon OpenSearch on AWS)
- Sync: Dual-write on product changes, plus Kafka consumers (added later, `ProductEventConsumer`)

**Trade-off Decision**:
- Chose synchronous dual-write over async Kafka
- Reason: Simpler, immediate consistency
- Acceptable: Product updates infrequent

**Design Choice: Dual-Write vs Kafka**

Option A: Dual-Write (Chosen first)
- Pro: Search index usually updated immediately
- Pro: Simpler implementation
- Con: Coupling, and no shared transaction: a failed index write is only logged
- Justified: Product updates infrequent (<1% traffic)

Option B: Kafka Async (Considered)
- Pro: Decoupled
- Pro: Resilient to ES downtime
- Con: Eventual consistency
- Con: More complex (event handling)

**Decision:** Dual-write acceptable for product catalog
(Low update frequency, consistency preferred)

**Update:** Kafka consumers were added alongside the dual-write, so the search index
also receives product, stock and delete events.

**Challenge**:
- LocalStack DynamoDB setup
    - Solution: Proper endpoint configuration
- Elasticsearch mapping
    - Fixed: Correct field types
- Kafka serialization issues (3 hours debugging)
    - Problem: Class path conflicts
    - Solution: Shared `common/events` module
- Database schema design
    - Challenge: Denormalization strategy
    - Solution: `itemsJson` field with JPA converters


---

### Phase 5: Flash Sale and Reliability
**Flash sale (`secKillService`)**:
- Atomic Redis Lua script for stock deduction and reservation
- One pending reservation per user per product; reservations expire after 15 minutes
- Quantity must be positive
- Confirmed reservations are sent to OrderCommandService through Kafka

**Reliability and observability**:
- Outbox pattern in OrderCommandService
- Retry and dead-letter handling for Kafka consumers
- Tracing with OpenTelemetry and Jaeger

**Rate limiting (API Gateway)**:
- Non-blocking sliding window in Redis, 500 ms timeout, fails open
- 5 requests per second per user on `/api/seckill/seckill`; 1,000 per minute general limit
- Not yet limited: `/api/auth/**`, `/api/debug/**`

---

### Known Gaps
- No role check on product create, update, delete or stock deduction
- No ownership check on order queries
- `/api/cart/internal/{userId}` is reachable through the gateway
- No HTTPS on the load balancer
- Failed orders do not appear to return stock to the flash sale

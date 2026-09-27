# ADR-0019: Adopt Avro and a Schema Registry

- **Status:** Proposed — **not implemented**
- **Date:** 2026-09-27
- **Deciders:** Mehdi SAOUDI
- **Supersedes (on implementation):** [ADR-0005](0005-json-wire-format.md)
- **Related:** [ADR-0018](0018-migrate-to-structured-streaming.md) (blocking prerequisite), [ADR-0024](0024-parent-pom-and-shared-module.md), [ADR-0020](0020-dead-letter-topic.md)

## Context

The Kafka payload is the only contract between two modules that share no code
([ADR-0016](0016-standalone-maven-modules.md)), and today it is an unenforced convention: a
set of field names written by `News.jsonAsString()` and read by string literals in
`NewsStreamConsumer` ([ADR-0005](0005-json-wire-format.md)).

The failure this produces is specific and bad. Rename `body` to `articleBody` in the producer
and:

- both modules compile;
- the build passes;
- the broker accepts every record;
- the consumer throws `JSONException` per record, catches it, logs it, and **drops it**.

Total data loss for that stream, manifesting only as log volume. Nothing — not the compiler,
not the build, not the broker — detects it. Adding a consumer makes it worse: each must
independently know the convention, and each discovers a violation at runtime.

The original rejection of Avro was a stack constraint, not a judgement: Confluent's serializers
of the Kafka 0.8 era were awkward, and `from_avro` does not exist in the Spark 1.x API. Both
constraints disappear with [ADR-0018](0018-migrate-to-structured-streaming.md).

## Decision

Replace JSON string payloads with **Avro, backed by Confluent Schema Registry**.

**Schemas** live under `schemas/` as the versioned source of truth:

```
schemas/actor-v1.avsc      # id, name, birthDate, birthPlace, gender
schemas/news-v1.avsc       # id, head, body, link, publishTime, id_actor
```

Every field is declared nullable with a default, so an absent upstream value is representable
rather than a failure:

```json
{"name": "birthPlace", "type": ["null", "string"], "default": null}
```

**Producer** — `KafkaAvroSerializer`, schemas registered at startup:

```java
props.put(VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class.getName());
props.put("schema.registry.url", AppConfig.get("schema.registry.url"));
props.put("auto.register.schemas", false);   // register via CI, not at runtime
```

**Consumer** — Spark 3.x `from_avro` against the registry:

```java
Dataset<Row> news = spark.readStream().format("kafka")
    .option("subscribe", TOPIC).load()
    .select(from_avro(col("value"), schemaRegistryConfig).as("n"))
    .select("n.*");
```

**Compatibility mode:** `BACKWARD` per subject — a new schema must be readable by consumers
using the previous one. Adding an optional field is allowed; removing or renaming a required
field is rejected at registration.

**Codegen:** `avro-maven-plugin` generates `Actor` and `News` into the shared module from
[ADR-0024](0024-parent-pom-and-shared-module.md), replacing the hand-written models and their
`jsonAsString()` methods. This is what makes the contract compile-time.

## Consequences

### Positive

- **A rename becomes a build failure, not silent data loss.** This is the entire point.
  Generated classes mean the producer will not compile against a field that no longer exists,
  and registry compatibility rules reject an incompatible schema before any record is produced.
- **Schema evolution has actual rules.** `BACKWARD` compatibility lets the producer add fields
  and deploy independently of consumers, which is currently true only by luck.
- **One authoritative definition.** `.avsc` files replace three parallel representations: the
  producer's `jsonAsString()`, the consumer's `getString()` literals, and the `StructType`
  that [ADR-0018](0018-migrate-to-structured-streaming.md) would otherwise need.
- **Nullability becomes explicit**, so "the API omitted `birthPlace`" is a representable state
  rather than a `JSONException`.
- **Smaller payloads.** Binary encoding with the schema referenced by ID rather than repeated
  per record — material for kilobyte article bodies with repeated field names.
- **A new consumer is safe by construction**, needing only the registry.
- **Deserialization failures become classifiable**, which is what makes
  [ADR-0020](0020-dead-letter-topic.md) able to distinguish a poison record from a transient
  sink error.

### Negative

- **Hard prerequisite: [ADR-0018](0018-migrate-to-structured-streaming.md).** `from_avro` does
  not exist before Spark 3.x, and the Kafka 0.8 consumer cannot use the current Confluent
  client. This cannot land first, and attempting it against Spark 1.6 means hand-rolled
  deserialization that discards most of the benefit.
- **A registry to run, and it becomes a hard dependency of the producer.** Registry down means
  serialization fails, which means ingestion stops. Today the producer depends only on Kafka.
  This trades availability for correctness — defensible, but it is a real trade.
- **Payloads stop being human-readable.** `kafka-console-consumer.sh` shows binary;
  debugging needs `kafka-avro-console-consumer` with registry access. The inspectability that
  made JSON right during development is genuinely lost.
- **A code-generation step** in the build, and generated sources to configure in the IDE.
- **Confluent components are not Apache-licensed.** Schema Registry is under the Confluent
  Community License. Fine here; worth knowing.
- **Existing topic data becomes unreadable.** JSON records already in the topics cannot be
  deserialized by an Avro consumer. Either drain the topics, use new topic names, or accept a
  clean break — a decision that must be made explicitly at migration time.
- **Two more classpath dependencies** (`kafka-avro-serializer`, `avro`) on both sides, from a
  non-central repository (`packages.confluent.io`), which the build must be configured to
  reach.

### Neutral

- Keys stay `String` ([ADR-0004](0004-topic-per-entity-keyed-by-id.md)); only values become
  Avro. Keying is unaffected.
- All-`text` Cassandra columns ([ADR-0008](0008-cassandra-query-first-data-model.md)) are
  unaffected — this types the wire, not the store. Typing the store is a separate decision.
- `auto.register.schemas=false` means registration is a deliberate CI step, which is the right
  default but adds a deployment step.

## Alternatives considered

### Protobuf with the same registry

Comparable guarantees, and `.proto` files are arguably more readable. Rejected on fit: Avro's
reader/writer schema resolution is designed for exactly the "consumer reads data written by a
different schema version" problem, and the Kafka tooling and Spark `from_avro` integration are
more mature.

### JSON Schema validation, no registry, no binary format

A `.json` schema in the repo validated on both sides. Keeps payloads readable, needs no
service, works on the current Spark. **Addresses the worst consequence of
[ADR-0005](0005-json-wire-format.md) at a fraction of the cost**, and it is not blocked by
anything. Rejected as the end state — no evolution rules, no registry-enforced compatibility,
validation only as strict as each side remembers to be — but it is clearly the right
*interim* move, and it can ship today.

### JSON Schema *with* the Confluent registry

Confluent supports JSON Schema subjects, giving compatibility enforcement while keeping
readable payloads. A genuinely reasonable middle path, worth reconsidering if payload
inspectability turns out to matter more than size.

### Shared constants or a shared model class only

Extract the field names into the shared module from
[ADR-0024](0024-parent-pom-and-shared-module.md). Cheapest option, catches renames at compile
time, no new infrastructure. Rejected as insufficient — no evolution story and no protection
against a producer deployed ahead of its consumers — but it is the zero-cost first step.

## Verification (once implemented)

- `schemas/*.avsc` exist and are registered; `avro-maven-plugin` configured.
- No `jsonAsString()` remains; no `new JSONObject(record._2)` in the consumers.
- Producer uses `KafkaAvroSerializer`; consumers use `from_avro`.
- Registry subjects show `BACKWARD` compatibility.
- **Acceptance test:** rename a required field in one `.avsc` and confirm schema registration
  is *rejected* — not that the pipeline happens to keep working.

## Notes

Sequencing: shared constants (now) → JSON Schema validation (now, optional) →
[ADR-0018](0018-migrate-to-structured-streaming.md) → this. The first two are cheap, unblocked,
and remove most of the present risk; do not let them wait on the Spark migration.
# ADR-0005: Use plain JSON strings as the Kafka wire format

- **Status:** Accepted
- **Date:** 2026-09-27 (retrospective — decision made during initial development)
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0019](0019-avro-and-schema-registry.md) (proposed replacement), [ADR-0016](0016-standalone-maven-modules.md), [ADR-0008](0008-cassandra-query-first-data-model.md)

## Context

Producer and consumer live in separate Maven modules with no shared code
([ADR-0016](0016-standalone-maven-modules.md)), so the Kafka payload *is* the contract
between them. Something has to define it.

The constraints in play at the time:

- The upstream API returns JSON. Any binary format means a transcoding step and a schema
  that must be kept in step with an API we do not control.
- The consumer side runs **Spark 1.6.2 with Scala 2.10** and the **Kafka 0.8** client
  ([ADR-0006](0006-spark-streaming-dstream-api.md)). Confluent's Avro serializers and
  Schema Registry client of that era targeted Kafka 0.9+; the versions that work against a
  0.8 `SimpleConsumer` are old, thinly documented, and the `from_avro` /
  `spark-avro` integration that makes Avro pleasant does not exist in the Spark 1.x
  DataFrame API.
- Field shapes were still moving. `Actor` and `News` gained and lost fields as the API
  clients were written. A registry-enforced schema during that phase means a registration
  round-trip for every exploratory change.
- Debugging needed to be possible with `kafka-console-consumer.sh` and nothing else.

There is also a shape mismatch worth naming: the serving model stores every column as
`text` ([ADR-0008](0008-cassandra-query-first-data-model.md)). A strongly-typed wire
format would impose types in the middle of a pipeline that is untyped at both ends.

## Decision

Serialise every Kafka payload as a **UTF-8 JSON string**, with `StringSerializer` on the
producer and `StringDecoder` on the consumer. No schema registry, no binary encoding, no
validation beyond what the consumer's field reads imply.

The contract is defined by the producers' `jsonAsString()` methods:

```java
// util.Actor
{"id","name","birthDate","birthPlace","gender"}
// util.News
{"id","head","body","link","publishTime","id_actor"}
```

Consumers read fields positionally by name via `org.json.JSONObject.getString(...)`,
wrapped in a per-record `try/catch`.

## Consequences

### Positive

- **Inspectable with standard tooling.** `kafka-console-consumer.sh` shows the actual
  payload. During development this was worth more than type safety.
- **No transcoding on either side.** The API returns JSON; the producer reshapes it and
  forwards JSON.
- **Additive changes are free.** A new field is ignored by an old consumer with no
  coordination and no deployment ordering.
- **No registry to run**, and no dependency on Confluent components that do not work
  against a Kafka 0.8 consumer.

### Negative

- **The contract is unenforced and undiscoverable.** It exists only as a matched pair of
  `jsonAsString()` and `getString()` calls in two modules that do not depend on each other.
  Nothing detects a mismatch — not the compiler, not the build, not the broker.
- **Field renames and removals break the consumer at runtime, per record.**
  `JSONObject.getString("body")` throws `JSONException`, which is caught, logged, and the
  record is **dropped** ([ADR-0020](0020-dead-letter-topic.md)). A rename therefore
  manifests as silent, total data loss for that stream, visible only as log noise.
- **Everything is a string.** `publishTime` is parsed by `split("T")[1].substring(0,5)` in
  `NewsProducer.buildNewsMap()` — a format assumption with no validation. A timestamp
  without a `T` throws at runtime.
- **Payload overhead.** Article bodies carry JSON escaping and repeated field names.
  Measurably worse than Avro, though the absolute volume makes this the least important
  item here.
- **No schema evolution story at all** — not just weak, absent.

### Neutral

- Producer uses Jackson as a declared dependency but domain objects hand-build JSON with
  `org.json.JSONObject`. Two JSON libraries, one actually used for serialisation.
- The consumer's `try/catch`-and-drop is what keeps a malformed record from wedging the
  stream. That resilience is real, and it is also what makes the failure silent.

## Alternatives considered

### Avro + Confluent Schema Registry

The right answer, and the one proposed in [ADR-0019](0019-avro-and-schema-registry.md).
Rejected *now*, not on merit: the Kafka 0.8 / Spark 1.6 consumer stack cannot use the
current Confluent client cleanly, and the schema was still in flux. Blocked behind
[ADR-0018](0018-migrate-to-structured-streaming.md).

### Protobuf

Same registry-and-codegen benefits, plus a `.proto` file as a genuine shared artifact.
Rejected for the same stack reason, and because Avro is the better fit for Kafka
specifically — reader/writer schema resolution is designed for exactly this problem.

### JSON Schema validation without a registry

A `.json` schema file in the repo, validated on both sides. Cheap, and it would have caught
renames. Rejected at the time as ceremony for a two-consumer system — in hindsight the
weakest of the rejections, since it addresses the worst consequence above at almost no
cost.

### Java serialization

Rejected outright: JVM-coupled, version-fragile, opaque on the wire, and a deserialization
attack surface.

## Verification

- `util/Actor.jsonAsString()`, `util/News.jsonAsString()` — the producer half of the
  contract.
- `ActorStreamConsumer` / `NewsStreamConsumer` — `new JSONObject(record._2)` followed by
  `getString(...)` per field: the consumer half.
- `ActorProducer.createProducer()` — `StringSerializer` for key and value.
- Neither `pom.xml` references `io.confluent` or `avro`.

## Notes

The cheapest partial mitigation, short of ADR-0019: extract the field names into shared
constants and add a round-trip test. That would turn a runtime rename failure into a
compile-time or test failure without introducing a registry.
# Kram

**Kram** is a Java 25 distributed workflow and job orchestration engine.

The goal is to build a reliable execution system for **long-running, stateful, distributed workflows**, focusing on scheduling, coordination, failure recovery, and durable state.

## Core Architecture

```text
                 Workflow Client
                       │
                       ▼
                 ┌─────────────┐
                 │  Kram API   │
                 └──────┬──────┘
                        │
                        ▼
                ┌──────────────┐
                │ Kram Engine  │
                │  Scheduler   │
                └──────┬───────┘
                       │
              Message Broker API
                       │
             ┌─────────┴─────────┐
             ▼                   ▼
          ┌──────┐           ┌──────┐
          │ Setu │           │Kafka │
          └──────┘           └──────┘
             │                   │
             └─────────┬─────────┘
                       ▼
                 ┌──────────┐
                 │ Workers  │
                 └────┬─────┘
                      │
                      ▼
                ┌─────────────┐
                │ PostgreSQL  │
                │ Workflow    │
                │ State       │
                └─────────────┘
```

## Responsibilities

* **Kram API** — workflow submission and management
* **Kram Engine** — scheduling, state transitions, retries, and coordination
* **Message Broker API** — abstraction for task/event transport
* **Setu** — development/default broker implementation
* **Kafka** — alternative industry-standard broker implementation
* **Workers** — execute individual workflow tasks
* **PostgreSQL** — durable workflow/task state and execution metadata

## Goals

* Workflow and DAG definitions
* Distributed task scheduling
* Worker registration and task leasing
* Task retries with exponential backoff
* Timeouts and failure handling
* Persistent workflow state
* Idempotent task execution
* Worker failure detection and recovery
* Concurrency limits
* Scheduled workflows
* Dead-letter / permanently failed tasks
* Workflow compensation / Saga support
* Replaceable message-broker integration

## Architecture Principle

Kram must **not depend directly on Setu or Kafka**.

```text
Kram Engine
     │
     ▼
MessagePublisher / MessageSubscriber
     │
     ├── Setu adapter
     └── Kafka adapter
```

The broker implementation should be replaceable without modifying the workflow scheduling or execution logic.

## Tech

* Java 25
* Maven
* Setu
* PostgreSQL
* Java concurrency / networking
* Docker
* Kubernetes — later

## Success Criteria

Kram should demonstrate:

* Reliable execution across multiple workers
* Recovery from worker/scheduler failures
* Durable workflow state across restarts
* Correct retry and timeout semantics
* Controlled concurrent execution
* Measured task throughput and scheduling latency
* Clean separation between orchestration and message transport
* Ability to switch between Setu and Kafka without changing core workflow logic

### Core Idea

> **Kram decides what work needs to happen, when it happens, and whether it succeeded. The message broker is replaceable.**

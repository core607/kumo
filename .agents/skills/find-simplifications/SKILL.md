---
name: find-simplifications
description: Assess a cleanup or remove unnecessary maintained code.
---

# Test a simplification

Identify the behavior and decision behind the candidate. Look for duplicate sources of truth, unused public surfaces, speculative options and compatibility branches. Search direct callers, dynamic registration, serialized names and shipped consumers. Distinguish production use from fixtures.

Show what can be deleted and how to verify remaining behavior. Retain complexity required for safety, durability or a supported contract. Escalate changes in product scope through [product review](../product-review/SKILL.md). Report no candidate when evidence is weak.

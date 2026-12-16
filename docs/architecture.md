# Architecture

```mermaid
flowchart TB
  SQL --> Lexer --> Parser --> AST --> Binder[Binder: names, types] --> Planner[Logical plan → rules → physical plan]
  Planner --> Exec[Volcano iterators]
  Exec --> Catalog
  Exec --> BT[B+tree access methods]
  BT --> BP[Buffer pool: LRU-K/clock]
  BP --> Pager[Pager: 4 KiB pages, file I/O]
  BP --> WAL[WAL: redo log, checkpoints]
```

## Module dependencies
```mermaid
flowchart LR
  storage --> sql --> api
  api --> cli
  api --> bench
  api --> it
```

Dependencies point from the lower layer to the layer that uses it. `tinybase-storage` has no dependency on any other module, so the page and recovery logic can be tested in isolation.

## B+tree
```mermaid
flowchart TB
  Root["root (interior, id never changes)"] --> A["interior"]
  Root --> B["interior"]
  A --> L1["leaf"]
  A --> L2["leaf"]
  B --> L3["leaf"]
  B --> L4["leaf"]
  L1 -.next.-> L2 -.next.-> L3 -.next.-> L4
  L2 --> O1["overflow"] --> O2["overflow"]
```

Solid arrows are child pointers; dotted arrows are the next-leaf chain used by range scans. A leaf cell whose value is longer than 768 bytes points to a chain of overflow pages. Page layout, limits and rebalancing rules are in `docs/DECISIONS.md`.

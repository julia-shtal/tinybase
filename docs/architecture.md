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

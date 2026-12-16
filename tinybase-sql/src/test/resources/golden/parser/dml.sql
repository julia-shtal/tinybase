INSERT INTO t VALUES (1, 'a', NULL);
INSERT INTO t (id, name) VALUES (1, 'a'), (2, 'b'), (?, ? + 1);
UPDATE t SET a = 1;
UPDATE t SET a = a + 1, b = 'x' WHERE id IN (1, 2) AND NOT deleted;
DELETE FROM t;
DELETE FROM t WHERE id BETWEEN 10 AND 20 OR name LIKE 'tmp%';

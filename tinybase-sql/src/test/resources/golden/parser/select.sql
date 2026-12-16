SELECT 1;
SELECT * FROM users;
SELECT u.*, o.total FROM users u JOIN orders o ON o.user_id = u.id;
SELECT DISTINCT name, age AS years FROM users WHERE age >= 18 AND name <> 'bob';
SELECT id i, name n FROM users u;
SELECT a FROM t WHERE a = 1 OR b = 2 AND c = 3;
SELECT a FROM t WHERE NOT a = 1 AND b;
SELECT dept, COUNT(*), SUM(salary), AVG(DISTINCT salary) FROM emp GROUP BY dept HAVING COUNT(*) > 2 ORDER BY dept DESC, 2 ASC LIMIT 10 OFFSET 5;
SELECT * FROM a JOIN b ON a.id = b.a_id;
SELECT * FROM a INNER JOIN b ON a.id = b.a_id LEFT JOIN c ON c.id = b.c_id AND c.x > 0;
SELECT * FROM a LEFT OUTER JOIN b AS bb ON a.id = bb.id WHERE bb.id IS NULL;
SELECT x FROM t ORDER BY x LIMIT ? OFFSET ?;
select "Select", "my col" from "My Table";
SELECT a FROM t -- trailing comment
WHERE /* inline */ a = 1;

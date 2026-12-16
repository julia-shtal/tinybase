SELECT 1 + 2 * 3 - 4 / 5 % 6;
SELECT (1 + 2) * 3;
SELECT -5, - 5, -x, - -5, +7, -(1 + 2), 2 - -3, 2-3;
SELECT -9223372036854775808, 9223372036854775807;
SELECT 1.5, .5, 1e3, 2.5E-3, -1.5, -0.0, 3.;
SELECT 'it''s', '', 'multi
line';
SELECT TRUE, FALSE, NULL, ?, ?, ?;
SELECT a = 1, a == 1, a <> 1, a != 1, a < 1, a <= 1, a > 1, a >= 1;
SELECT a LIKE 'x%', a NOT LIKE 'x%', a IN (1, 2, 3), a NOT IN (1), a BETWEEN 1 AND 5, a NOT BETWEEN 1 AND 5;
SELECT a IS NULL, a IS NOT NULL, NOT a IS NULL;
SELECT a BETWEEN 1 AND 2 AND b, a BETWEEN b + 1 AND c * 2;
SELECT a = b = c, a < b = c < d;
SELECT t.a, "t"."b", COUNT(*), count(DISTINCT x), f(), f(1, 2 + 3);
SELECT a OR b AND c OR d, NOT NOT a, NOT a AND NOT b;
SELECT a + 1 IN (2, 3) AND b LIKE 'x' OR c;

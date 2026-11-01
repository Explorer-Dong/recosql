PRAGMA disable_optimizer;
SELECT unnest([[1, 2], [3]], recursive := true) AS x,
       unnest([10, 11, 12]) AS y;

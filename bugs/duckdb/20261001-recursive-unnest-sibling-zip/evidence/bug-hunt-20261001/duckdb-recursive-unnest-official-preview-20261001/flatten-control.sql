SELECT unnest(flatten([[1, 2], [3]])) AS x,
       unnest([10, 11, 12]) AS y;

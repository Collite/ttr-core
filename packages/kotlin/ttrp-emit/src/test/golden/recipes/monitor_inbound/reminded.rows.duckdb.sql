SELECT "t"."line_id", COUNT("p_2c1cf421"."run") AS "reminders"
FROM (SELECT "p_94a87646"."line_id", "p_94a87646"."request_number", "p_94a87646"."item", "p_94a87646"."quantity", "p_94a87646"."way", "p_94a87646"."customer0" AS "customer", "p_94a87646"."email" AS "customer_email", "p_7d39f2a5"."id" AS "obligation_id", "p_7d39f2a5"."due", "p_7d39f2a5"."state" AS "obligation_state"
        FROM "p_94a87646"
            INNER JOIN "p_7d39f2a5" ON "p_7d39f2a5"."entity" = 'return_request_line' AND "p_7d39f2a5"."key" = CAST("p_94a87646"."line_id" AS VARCHAR(65536)) AND "p_7d39f2a5"."kind" = 'inbound' AND "p_7d39f2a5"."state" IN ('open', 'overdue', 'reopened')) AS "t"
    LEFT JOIN "p_2c1cf421" ON "t"."line_id" = "p_2c1cf421"."line_id" AND "p_2c1cf421"."route" = 'remind'
GROUP BY "t"."line_id"

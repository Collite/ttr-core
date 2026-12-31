SELECT "t2"."line_id", COUNT("monitor_inbound_verdict"."run") AS "reminders"
FROM (SELECT "t0"."line_id", "t0"."request_number", "t0"."item", "t0"."quantity", "t0"."way", "t0"."customer0" AS "customer", "t0"."email" AS "customer_email", "obligation"."id" AS "obligation_id", "obligation"."due", "obligation"."state" AS "obligation_state"
        FROM (SELECT "t"."line_id", "t"."request_number", "t"."line_no", "t"."item", "t"."quantity", "t"."unit_price", "t"."reason", "t"."requested_resolution", "t"."requested_variant", "t"."state", "t"."way", "t"."customer", "t"."customer0", "t"."order_number", "t"."channel", "t"."requested_date", "t"."state0", "customer"."customer_id", "customer"."addr", "customer"."cdemo", "customer"."hdemo", "customer"."birth_year", "customer"."center", "customer"."email"
                FROM (SELECT "return_request_line"."line_id", "return_request_line"."request_number", "return_request_line"."line_no", "return_request_line"."item", "return_request_line"."quantity", "return_request_line"."unit_price", "return_request_line"."reason", "return_request_line"."requested_resolution", "return_request_line"."requested_variant", "return_request_line"."state", "return_request_line"."way", "return_request_line"."customer", "return_request"."customer" AS "customer0", "return_request"."order_number", "return_request"."channel", "return_request"."requested_date", "return_request"."state" AS "state0"
                        FROM "return_request_line"
                            INNER JOIN "return_request" ON "return_request_line"."request_number" = "return_request"."request_number") AS "t"
                    LEFT JOIN "customer" ON "t"."customer0" = "customer"."sk") AS "t0"
            INNER JOIN "obligation" ON "obligation"."entity" = 'return_request_line' AND "obligation"."key" = CAST("t0"."line_id" AS VARCHAR) AND "obligation"."kind" = 'inbound' AND "obligation"."state" IN ('open', 'overdue', 'reopened')
        WHERE "t0"."state" = 'awaiting_goods') AS "t2"
    LEFT JOIN "monitor_inbound_verdict" ON "t2"."line_id" = "monitor_inbound_verdict"."line_id" AND "monitor_inbound_verdict"."route" = 'remind'
GROUP BY "t2"."line_id"

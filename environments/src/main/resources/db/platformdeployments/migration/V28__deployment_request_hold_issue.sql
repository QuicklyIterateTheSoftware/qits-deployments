-- THE ISSUE A HELD DEPLOY FILES (qits-2803).
--
-- A request held for a person's approval (V22) waited with nothing on the board saying so. The
-- component now files an OPEN issue at qits-projects for each held request, and resolves it once
-- the request is approved, declined, or overtaken by a newer release of its application
-- (`HoldIssues`):
--
--   hold_issue              the issue's qualified id, null while none is filed
--   hold_issue_resolved_at  when this component resolved it, null while it is open
--
-- Both nullable with no backfill: `HoldIssues.sweep` files the issue of a request that is still
-- held and still the newest release of its application, so a request held before this column gets
-- one on the first pass, and an older one, which nothing can approve any more, gets none.
alter table pd_deployment_request add column hold_issue text;
alter table pd_deployment_request add column hold_issue_resolved_at timestamp(6) with time zone;

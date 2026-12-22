-- Feedback from the apps (kpui's docs/USER-FEEDBACK.md; docs/architecture.md, "Feedback").

-- The address a sender of feedback left to be answered at, beside the number of the issue the
-- report became. The issue is public and the address is not, so it is kept here, where only
-- the operator reads it (`kpui-backend admin feedback-contacts`); the retention job deletes it
-- after `kpui.feedback.contact-retention`. A report without an address leaves no row.
CREATE TABLE feedback_contacts (
    issue_number BIGINT       NOT NULL PRIMARY KEY,
    issue_url    VARCHAR(500) NOT NULL,
    contact      VARCHAR(200) NOT NULL,
    created_at   BIGINT       NOT NULL
);

ALTER TABLE public_campaign_applications
    DROP CONSTRAINT public_campaign_applications_status_check,
    ADD CONSTRAINT public_campaign_applications_status_check
        CHECK (status IN ('PENDING','REVISION','APPROVED','REJECTED','WITHDRAWN','REVOKED')) NOT VALID;
ALTER TABLE public_campaign_applications VALIDATE CONSTRAINT public_campaign_applications_status_check;

-- Older API replicas can still offer spectator admission during a rolling update.
CREATE FUNCTION trpg_guard_revoked_campaign_membership() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT FROM public_campaigns pc
        JOIN public_campaign_applications a ON a.campaign_id=pc.id
        WHERE pc.server_id=NEW.server_id AND a.user_id=NEW.user_id AND a.status='REVOKED'
    ) THEN
        RETURN NULL;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_revoked_campaign_membership BEFORE INSERT ON members
FOR EACH ROW WHEN (NEW.role='MEMBER') EXECUTE FUNCTION trpg_guard_revoked_campaign_membership();

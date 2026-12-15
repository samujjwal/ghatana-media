-- Disposable empty PostgreSQL database only.
\set ON_ERROR_STOP on
CREATE ROLE media_pxd291_qualification;
CREATE ROLE media_pxd291_destination;
CREATE ROLE media_pxd291_profile;
CREATE ROLE qualifier LOGIN IN ROLE media_pxd291_qualification;
CREATE ROLE receiver LOGIN IN ROLE media_pxd291_destination;
CREATE ROLE approver LOGIN IN ROLE media_pxd291_profile;
CREATE ROLE worker LOGIN;
\ir ../../providers/aws-postgresql/src/main/resources/db/media-runtime-vendor/postgresql/V079__media_transcode_profile_approvals.sql
\ir transcode-authority.sql
CREATE FUNCTION public.sample() RETURNS media_pxd291.proposal LANGUAGE sql AS $$
    SELECT ROW('decision','profile','qualification','destination','provider','version','profile-version',
        'sha256:'||repeat('a',64),'sha256:'||repeat('b',64),date_trunc('day',now())+interval '2 days',
        1024,2048,1,0,1000)::media_pxd291.proposal
$$;
SET SESSION AUTHORIZATION worker;
DO $$ BEGIN
    PERFORM media_pxd291.decide('profile', public.sample());
    RAISE EXCEPTION 'worker admitted';
EXCEPTION WHEN insufficient_privilege THEN NULL; END $$;
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION qualifier;
SELECT media_pxd291.decide('qualification',public.sample());
SELECT media_pxd291.decide('qualification',public.sample());
DO $$ BEGIN
    PERFORM media_pxd291.decide('profile',public.sample());
    RAISE EXCEPTION 'wrong role admitted';
EXCEPTION WHEN insufficient_privilege THEN NULL; END $$;
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION approver;
DO $$ BEGIN
    PERFORM media_pxd291.decide('profile',public.sample());
    RAISE EXCEPTION 'missing destination admitted';
EXCEPTION WHEN raise_exception THEN
    IF SQLERRM <> 'missing current qualification or destination acceptance' THEN RAISE; END IF;
END $$;
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION receiver;
DO $$ DECLARE p media_pxd291.proposal := public.sample(); BEGIN
    p.maximum_input_bytes := 2;
    PERFORM media_pxd291.decide('destination',p);
    RAISE EXCEPTION 'different budget admitted';
EXCEPTION WHEN raise_exception THEN
    IF SQLERRM <> 'expired, withdrawn or conflicting proposal' THEN RAISE; END IF;
END $$;
SELECT media_pxd291.decide('destination',public.sample());
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION approver;
SELECT media_pxd291.decide('profile',public.sample());
SELECT media_pxd291.decide('profile',public.sample());
DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM public.media_transcode_profile_approvals
        WHERE decision_ref='decision' AND approved_by_principal_id='approver'
        AND configuration_digest=(public.sample()).configuration_digest
        AND valid_until=(public.sample()).valid_until AND maximum_attempts=1)
    THEN RAISE EXCEPTION 'wrong approval'; END IF;
END $$;
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION receiver;
SELECT media_pxd291.withdraw('decision','event','destination retired');
DO $$ BEGIN
    IF NOT EXISTS (SELECT FROM public.media_transcode_profile_approval_events
        WHERE decision_ref='decision' AND recorded_by_principal_id='receiver' AND event_kind='REVOKED')
    THEN RAISE EXCEPTION 'wrong revocation'; END IF;
END $$;

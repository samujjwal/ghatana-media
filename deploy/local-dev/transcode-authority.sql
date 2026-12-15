-- Install once as a protected database owner after V079. No logins or grants to workers.
\set ON_ERROR_STOP on
BEGIN;
CREATE SCHEMA media_pxd291;
REVOKE ALL ON SCHEMA media_pxd291 FROM PUBLIC;
SET LOCAL search_path = pg_catalog, media_pxd291, pg_temp;

CREATE TYPE media_pxd291.proposal AS (
    decision_ref text, profile_approval_ref text, qualification_ref text, destination_approval_ref text,
    provider_profile_ref text, provider_profile_version text, profile_version_ref text,
    configuration_digest text, target_schema_digest text, valid_until timestamptz,
    maximum_input_bytes bigint, maximum_output_bytes bigint, maximum_attempts integer,
    maximum_cost_units bigint, maximum_duration_ms bigint
);
CREATE TABLE media_pxd291.endorsement (
    decision_ref text NOT NULL,
    purpose text NOT NULL CHECK (purpose IN ('qualification','destination')),
    proposal media_pxd291.proposal NOT NULL,
    issuer name NOT NULL,
    issuer_oid oid NOT NULL,
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (decision_ref, purpose)
);
CREATE TABLE media_pxd291.withdrawal (
    decision_ref text PRIMARY KEY,
    issuer name NOT NULL,
    event_ref text UNIQUE NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE FUNCTION media_pxd291.decide(purpose text, p media_pxd291.proposal)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, media_pxd291, pg_temp AS $$
DECLARE
    t timestamptz;
    existing media_pxd291.endorsement;
BEGIN
    IF purpose IS NULL OR purpose NOT IN ('qualification','destination','profile')
       OR NOT pg_has_role(session_user, 'media_pxd291_' || purpose, 'MEMBER') THEN
        RAISE EXCEPTION 'unauthorized decision' USING ERRCODE = '42501';
    END IF;
    IF NOT (p IS NOT NULL) OR NOT isfinite(p.valid_until)
       OR p.configuration_digest !~ '^sha256:[a-f0-9]{64}$'
       OR p.target_schema_digest !~ '^sha256:[a-f0-9]{64}$'
       OR least(p.maximum_input_bytes,p.maximum_output_bytes,p.maximum_attempts,p.maximum_duration_ms) < 1
       OR p.maximum_attempts <> 1 OR p.maximum_input_bytes > 268435456
       OR p.maximum_cost_units < 0 OR length(p.provider_profile_version) > 128
       OR EXISTS (SELECT FROM unnest(ARRAY[p.decision_ref,p.profile_approval_ref,p.qualification_ref,
           p.destination_approval_ref,p.provider_profile_ref,p.provider_profile_version,p.profile_version_ref]) r
           WHERE length(r) NOT BETWEEN 1 AND 384 OR r ~ '[[:space:][:cntrl:]]') THEN
        RAISE EXCEPTION 'invalid proposal';
    END IF;
    -- Serialize with withdrawal and competing decisions for this single private profile.
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'decision requires read committed isolation';
    END IF;
    LOCK TABLE media_pxd291.endorsement IN SHARE ROW EXCLUSIVE MODE;
    t := clock_timestamp();
    IF p.valid_until <= t OR EXISTS (SELECT FROM media_pxd291.withdrawal WHERE decision_ref=p.decision_ref)
       OR EXISTS (SELECT FROM public.media_transcode_profile_approval_events WHERE decision_ref=p.decision_ref)
       OR EXISTS (SELECT FROM media_pxd291.endorsement e WHERE e.decision_ref=p.decision_ref
                  AND e.proposal IS DISTINCT FROM p) THEN
        RAISE EXCEPTION 'expired, withdrawn or conflicting proposal';
    END IF;
    IF purpose <> 'profile' THEN
        INSERT INTO media_pxd291.endorsement VALUES (p.decision_ref,purpose,p,session_user,to_regrole(quote_ident(session_user))::oid,t)
            ON CONFLICT DO NOTHING;
        SELECT * INTO STRICT existing FROM media_pxd291.endorsement e
            WHERE e.decision_ref=p.decision_ref AND e.purpose=decide.purpose;
        IF existing.issuer_oid <> to_regrole(quote_ident(session_user))::oid OR existing.issuer <> session_user THEN RAISE EXCEPTION 'different issuer'; END IF;
        RETURN existing.purpose || ' recorded';
    END IF;
    IF (SELECT count(*) FROM media_pxd291.endorsement e WHERE e.decision_ref=p.decision_ref
        AND e.proposal=p AND e.issuer_oid=to_regrole(quote_ident(e.issuer))::oid
        AND pg_has_role(e.issuer_oid, 'media_pxd291_' || e.purpose, 'MEMBER')) <> 2 THEN
        RAISE EXCEPTION 'missing current qualification or destination acceptance';
    END IF;
    IF EXISTS (SELECT FROM public.media_transcode_profile_approvals a
        WHERE a.profile_id='media.dev.transcode.flac-8khz-mono' AND a.profile_version='1'
          AND a.destination_ref='delivery-destination:media.dev.private-artifact-registration:1'
          AND a.approval_state='APPROVED' AND a.qualification_state='QUALIFIED'
          AND a.destination_state='APPROVED' AND a.valid_until>t AND a.valid_from<p.valid_until
          AND a.decision_ref<>p.decision_ref AND NOT EXISTS (
              SELECT FROM public.media_transcode_profile_approval_events v WHERE v.decision_ref=a.decision_ref))
    THEN RAISE EXCEPTION 'overlapping approval'; END IF;
    -- An identical retry after a lost response must not change the validity interval.
    IF EXISTS (SELECT FROM public.media_transcode_profile_approvals a
        WHERE a.decision_ref=p.decision_ref AND a.approved_by_principal_id=session_user
          AND a.approved_at=a.valid_from AND a.valid_until=p.valid_until
          AND a.profile_id='media.dev.transcode.flac-8khz-mono' AND a.profile_version='1'
          AND a.destination_ref='delivery-destination:media.dev.private-artifact-registration:1'
          AND a.destination_classification='PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION'
          AND a.approval_state='APPROVED' AND a.qualification_state='QUALIFIED' AND a.destination_state='APPROVED'
          AND ROW(a.decision_ref,a.profile_approval_ref,a.qualification_ref,a.destination_approval_ref,
              a.provider_profile_ref,a.provider_profile_version,a.profile_version_ref,a.configuration_digest,
              a.target_schema_digest,a.valid_until,a.maximum_input_bytes,a.maximum_output_bytes,
              a.maximum_attempts,a.maximum_cost_units,a.maximum_duration_ms)::media_pxd291.proposal=p)
    THEN RETURN p.decision_ref; END IF;
    INSERT INTO public.media_transcode_profile_approvals (
        decision_ref,profile_approval_ref,qualification_ref,destination_approval_ref,
        profile_id,profile_version,provider_profile_ref,provider_profile_version,profile_version_ref,
        configuration_digest,target_schema_digest,destination_ref,destination_classification,
        approval_state,qualification_state,destination_state,approved_by_principal_id,approved_at,
        valid_from,valid_until,maximum_input_bytes,maximum_output_bytes,maximum_attempts,
        maximum_cost_units,maximum_duration_ms)
    VALUES (p.decision_ref,p.profile_approval_ref,p.qualification_ref,p.destination_approval_ref,
        'media.dev.transcode.flac-8khz-mono','1',p.provider_profile_ref,p.provider_profile_version,
        p.profile_version_ref,p.configuration_digest,p.target_schema_digest,
        'delivery-destination:media.dev.private-artifact-registration:1',
        'PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION','APPROVED','QUALIFIED','APPROVED',
        session_user,t,t,p.valid_until,p.maximum_input_bytes,p.maximum_output_bytes,p.maximum_attempts,
        p.maximum_cost_units,p.maximum_duration_ms);
    RETURN p.decision_ref;
END $$;

CREATE FUNCTION media_pxd291.withdraw(ref text, event text, detail text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, media_pxd291, pg_temp AS $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'decision requires read committed isolation';
    END IF;
    LOCK TABLE media_pxd291.endorsement IN SHARE ROW EXCLUSIVE MODE;
    IF NOT EXISTS (SELECT FROM media_pxd291.endorsement e WHERE e.decision_ref=ref AND
        (pg_has_role(session_user,'media_pxd291_profile','MEMBER') OR
         pg_has_role(session_user,'media_pxd291_' || e.purpose,'MEMBER'))) THEN
        RAISE EXCEPTION 'unauthorized withdrawal' USING ERRCODE = '42501';
    END IF;
    IF event IS NULL OR btrim(event)='' OR length(event)>384 OR detail IS NULL
        OR btrim(detail)='' OR length(detail)>512 THEN RAISE EXCEPTION 'invalid withdrawal'; END IF;
    INSERT INTO media_pxd291.withdrawal VALUES (ref,session_user,event,clock_timestamp());
    INSERT INTO public.media_transcode_profile_approval_events
        (decision_ref,event_kind,event_ref,recorded_by_principal_id,occurred_at,detail)
        SELECT ref,'REVOKED',event,session_user,clock_timestamp(),detail
        FROM public.media_transcode_profile_approvals WHERE decision_ref=ref;
END $$;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA media_pxd291 FROM PUBLIC;
GRANT USAGE ON SCHEMA media_pxd291 TO media_pxd291_qualification, media_pxd291_destination, media_pxd291_profile;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA media_pxd291 TO media_pxd291_qualification, media_pxd291_destination, media_pxd291_profile;
GRANT SELECT ON ALL TABLES IN SCHEMA media_pxd291 TO media_pxd291_qualification, media_pxd291_destination, media_pxd291_profile;
GRANT SELECT ON public.media_transcode_profile_approvals, public.media_transcode_profile_approval_events
    TO media_pxd291_qualification, media_pxd291_destination, media_pxd291_profile;
COMMIT;

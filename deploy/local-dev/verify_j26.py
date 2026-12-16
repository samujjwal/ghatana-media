"""Run one real owner erasure against new, disposable stores. Never targets the installed Media API."""
import hashlib
import tempfile
import contextlib
import json
import os
import pathlib
import re
import secrets
import select
import shutil
import subprocess
import time
import uuid

import stack
import j26_speech


def require(ok, reason):
    if not ok:
        raise stack.StackError(reason)


def docker(*args, private=None, data=None):
    return stack._run(["docker", *args], env={**os.environ, **(private or {})},
                      input_bytes=data, timeout=90).stdout.decode().strip()


def identity(ref):
    result = docker("image", "inspect", "--format", "{{.Id}}", ref)
    require(re.fullmatch("sha256:[a-f0-9]{64}", result), "unresolved image")
    return result


def wait_for(check):
    for _ in range(60):
        try:
            if check():
                return
        except stack.StackError:
            pass
        time.sleep(1)
    raise stack.StackError("disposable dependency not ready")


def provider_mount(installed, digest, cleanup):
    if digest is None:
        return []
    require(re.fullmatch("[a-f0-9]{64}", digest), "invalid provider SHA-256")
    jar, = (installed / "lib").glob("aws-postgresql-*.jar")
    source = stack.MEDIA_ROOT / "providers/aws-postgresql/build/libs" / jar.name
    require(source.is_file() and not source.is_symlink(), "missing built provider")
    content = source.read_bytes()
    require(hashlib.sha256(content).hexdigest() == digest, "built provider digest mismatch")
    frozen = pathlib.Path(cleanup.enter_context(tempfile.TemporaryDirectory())) / jar.name
    frozen.write_bytes(content)
    frozen.chmod(0o400)
    return ["-v", f"{frozen}:/opt/media/lib/{jar.name}:ro"]


def tts_provider_mount(installed, digest, cleanup):
    """Overlay the freshly built TTS adapter only in the disposable application."""
    if digest is None:
        return []
    require(re.fullmatch("[a-f0-9]{64}", digest), "invalid TTS provider SHA-256")
    jar = installed / "lib/tts-service.jar"
    source = stack.MEDIA_ROOT / "modules/speech/tts-service/build/libs/tts-service.jar"
    require(jar.is_file() and not jar.is_symlink() and source.is_file() and not source.is_symlink(),
            "missing built or installed TTS provider")
    content = source.read_bytes()
    require(hashlib.sha256(content).hexdigest() == digest, "built TTS provider digest mismatch")
    frozen = pathlib.Path(cleanup.enter_context(tempfile.TemporaryDirectory())) / jar.name
    frozen.write_bytes(content)
    frozen.chmod(0o400)
    return ["-v", f"{frozen}:/opt/media/lib/{jar.name}:ro"]


def check_restore_candidate(current, candidate):
    """Reject a quarantined metadata restore unless the independent journal and copy inventory agree.

    This gate covers the explicitly queried database tables only. Object versions and external
    copies require their own inventory before a restore can be served.
    """
    if not current:
        raise stack.StackError("no independent erasure journal for this probe")
    if not all(isinstance(candidate.get(key), list) for key in ("journal", "artifacts", "copies")):
        return "INCOMPLETE_INVENTORY"
    if any(not isinstance(row, (list, tuple)) or len(row) != 6 for row in current + candidate["journal"]):
        return "INCOMPLETE_INVENTORY"
    if any(not isinstance(row, (list, tuple)) or len(row) != 2
           for row in candidate["artifacts"] + candidate["copies"]):
        return "INCOMPLETE_INVENTORY"
    if set(map(tuple, current)) - set(map(tuple, candidate["journal"])):
        return "MISSING_TOMBSTONE"
    erased = {(row[0], row[1]) for row in current}
    if erased.intersection(map(tuple, candidate["artifacts"])):
        return "ERASED_IDENTITY_PRESENT"
    if erased.intersection(map(tuple, candidate["copies"])):
        return "ERASED_DERIVED_RECORD_PRESENT"
    return "METADATA_COMPATIBLE"


def run(state, username, provider_sha256=None, speech_spool=False, speech_stream=False, voice_ui=False,
        tts_provider_sha256=None):
    env = dict(os.environ, MEDIA_J26_OWNER_USERNAME=username)
    env.setdefault("MEDIA_DEV_CHROMIUM_EXECUTABLE", "/usr/bin/google-chrome")
    stack._installed_owner_environment(state, env, "J26")
    settings = stack._env_values(state)
    project = stack._load_json(state / "target.json")["composeProject"]
    live = env["MEDIA_J26_CONTAINER"]
    installed_image = docker("inspect", "--format", "{{.Image}}", live)
    installed = (stack.MEDIA_ROOT / "launcher/build/install/launcher").resolve(strict=True)
    mounts = json.loads(docker("inspect", "--format", "{{json .Mounts}}", live))
    require(any(m["Destination"] == "/opt/media" and not m["RW"] and m["Source"] == str(installed)
                for m in mounts), "launcher distribution is not the verified read-only installation")
    shared = project + "_default"
    run_id = "j26-" + uuid.uuid4().hex
    label = "ghatana.media.disposable=" + run_id
    password = secrets.token_urlsafe(32)
    db_name, s3_name = run_id + "-db", run_id + "-s3"
    bucket = run_id + "-objects"
    print("Verified installed issuer, workspace and launcher. Starting disposable stores.", flush=True)
    with contextlib.ExitStack() as cleanup:
        overlay = provider_mount(installed, provider_sha256, cleanup)
        overlay.extend(tts_provider_mount(installed, tts_provider_sha256, cleanup))
        speech_env = {}
        if speech_spool or speech_stream or voice_ui:
            speech_mounts, speech_env = j26_speech.runtime_mounts()
            cleanup.enter_context(j26_speech.temporary_scope(state, username))
            overlay.extend(speech_mounts)
            env["MEDIA_J26_SPEECH_SPOOL"] = "true"
        # Freeze only the catalog's hash-bound evidence for the disposable app.
        # The product registrar remains a separately authenticated workload.
        registrar = stack._ensure_product_license_registrar_identity(state, settings)
        registrar_secret = state / "secrets/media-product-license-registrar-client-secret"
        stack._read_private(registrar_secret, max_bytes=4096)
        source_registrar = stack._ensure_license_registrar_identity(state, settings)
        source_ingester = stack._ensure_license_ingester_identity(state, settings)
        source_registrar_secret = state / "secrets/media-license-source-registrar-client-secret"
        stack._read_private(source_registrar_secret, max_bytes=4096)
        evidence = pathlib.Path(cleanup.enter_context(tempfile.TemporaryDirectory()))
        catalog_path = stack.MEDIA_ROOT / "config/development/verified-source-license-catalog.json"
        catalog = json.loads(catalog_path.read_text())
        for entry in catalog["entries"]:
            for ref_key, hash_key in (("verificationEvidenceRef", "verificationEvidenceSha256"),
                                      ("preparationManifestRef", "preparationManifestSha256")):
                ref = entry.get(ref_key)
                if not ref:
                    continue
                relative = pathlib.PurePosixPath(ref.rsplit("repo:", 1)[-1])
                require(not relative.is_absolute() and ".." not in relative.parts, "invalid catalog evidence path")
                source = stack.MEDIA_ROOT.joinpath(*relative.parts)
                require(source.resolve(strict=True) == source and source.is_file(), "invalid catalog evidence")
                content = source.read_bytes()
                require(hashlib.sha256(content).hexdigest() == entry[hash_key], "catalog evidence digest mismatch")
                target = evidence.joinpath(*relative.parts)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(content)
        shutil.copyfile(catalog_path, evidence / "catalog.json")
        network = docker("network", "create", "--internal", "--label", label, run_id)
        require(re.fullmatch("[0-9a-f]{64}", network), "unknown disposable network")
        cleanup.callback(docker, "network", "rm", network)

        def create(name, image, host, private, options, *command):
            args = ["create", "--name", name, "--label", label, "--network", host, *options]
            for key in private:
                args.extend(["--env", key])
            container = docker(*args, image, *command, private=private)
            require(re.fullmatch("[0-9a-f]{64}", container) and container != live, "invalid disposable container")
            cleanup.callback(docker, "rm", "-fv", container)
            return container

        db = create(db_name, identity("postgres:16-alpine"), network, {"POSTGRES_PASSWORD": password},
                    ["--tmpfs", "/var/lib/postgresql/data:size=512m"])
        s3 = create(s3_name, identity("localstack/localstack:3.8"), network, {"SERVICES": "s3"}, [])
        docker("start", db, s3)
        wait_for(lambda: "accepting connections" in docker("exec", db, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"))

        def sql(query, database="postgres"):
            return docker("exec", "-i", db, "psql", "-qAt", "-U", "postgres", "-d", database, "-v", "ON_ERROR_STOP=1",
                          data=query.encode())

        def objects(*args):
            return docker("exec", s3, "awslocal", "s3api", *args)

        wait_for(lambda: json.loads(objects("list-buckets"))["Buckets"] == [])
        objects("create-bucket", "--bucket", bucket)
        objects("put-bucket-versioning", "--bucket", bucket, "--versioning-configuration", "Status=Enabled")

        def versions():
            return json.loads(objects("list-object-versions", "--bucket", bucket)).get("Versions", [])

        require(not versions(), "bucket was not empty")
        jdbc = "jdbc:postgresql://127.0.0.1:15432/postgres"
        private = dict(MEDIA_RUNTIME_ENABLED="true", MEDIA_RUNTIME_ENVIRONMENT="dev", MEDIA_PROFILE="dev",
                       MEDIA_ISOLATED_DEVELOPMENT_EXECUTION="true", MEDIA_LOCAL_PROVIDER_ENABLED="true",
                       MEDIA_DEV_IDENTITY_ENABLED="false", MEDIA_EVENT_PLANE_ENABLED="false",
                       MEDIA_OIDC_REQUIRED="true", MEDIA_OIDC_ISSUER=stack.ISSUER,
                       MEDIA_OIDC_AUDIENCE=settings["WORKSPACE_OIDC_AUDIENCE"],
                       MEDIA_OIDC_JWKS_URI="https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/certs",
                       MEDIA_OIDC_TENANT_CLAIM="tenant_id", MEDIA_OIDC_PERMISSION_CLAIMS="realm_access.roles",
                       MEDIA_OIDC_CLOCK_SKEW_SECONDS="0", AUTH_GATEWAY_URL=settings["MEDIA_SHARED_HTTPS_URL"],
                       MEDIA_DEV_ERASURE_ENABLED="true", MEDIA_DEV_ERASURE_REQUIRE_OIDC="true",
                       MEDIA_DEV_SPEECH_SPOOL_DIR="/tmp/speech", MEDIA_HTTP_PORT="8090",
                       MEDIA_DEV_RENDER_FFMPEG="/usr/bin/ffmpeg", MEDIA_DEV_RENDER_FFPROBE="/usr/bin/ffprobe",
                       MEDIA_POSTGRES_JDBC_URL=jdbc, MEDIA_POSTGRES_USER="postgres",
                       MEDIA_POSTGRES_PASSWORD_REFERENCE="secret:env:MEDIA_DB_PASSWORD", MEDIA_DB_PASSWORD=password,
                       MEDIA_POSTGRES_DRIVER="org.postgresql.Driver", MEDIA_POSTGRES_POOL_SIZE="4",
                       MEDIA_PROJECT_TIMELINE_DEV_ENABLED="true", MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL=jdbc,
                       MEDIA_PROJECT_TIMELINE_SCHEMA="media_dev_j26", MEDIA_PROJECT_TIMELINE_POSTGRES_USER="postgres",
                       MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE="secret:env:MEDIA_DB_PASSWORD",
                       MEDIA_S3_BUCKET=bucket, MEDIA_S3_ENDPOINT=f"http://{s3_name}:4566", MEDIA_S3_REGION="us-east-1",
                       MEDIA_S3_PATH_STYLE="true", MEDIA_S3_REQUEST_CHECKSUM_CALCULATION="WHEN_REQUIRED",
                       MEDIA_S3_ACCESS_KEY_REFERENCE="secret:env:MEDIA_S3_ACCESS_KEY",
                       MEDIA_S3_SECRET_KEY_REFERENCE="secret:env:MEDIA_S3_SECRET_KEY",
                       MEDIA_S3_ACCESS_KEY="test", MEDIA_S3_SECRET_KEY="test",
                       JAVA_OPTS="-Djavax.net.ssl.trustStore=/run/media/trust.p12 -Djavax.net.ssl.trustStoreType=PKCS12 "
                                 "-Djavax.net.ssl.trustStorePassword=" + settings["TRUSTSTORE_PASSWORD"])
        private.update(MEDIA_RIGHTS_DEV_ENABLED="true", MEDIA_LICENSE_REGISTRAR_SUBJECT=registrar,
                       MEDIA_LICENSE_REGISTRAR_CLIENT_ID=stack.PRODUCT_LICENSE_REGISTRAR_CLIENT,
                       MEDIA_LICENSE_REGISTRAR_TOKEN_URL=f"https://shared-https:9443/realms/{stack.REALM}/protocol/openid-connect/token",
                       MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE="/run/secrets/media-product-license-registrar-client-secret",
                       MEDIA_LICENSE_SOURCE_CATALOG_FILE="/run/media/license-evidence/catalog.json",
                       MEDIA_LICENSE_EVIDENCE_ROOT="/run/media/license-evidence",
                       MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT=source_registrar,
                       MEDIA_DEV_LICENSE_INPUT_SUBJECT=source_ingester,
                       MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_ID=stack.LICENSE_REGISTRAR_CLIENT,
                       MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE="/run/secrets/media-license-source-registrar-client-secret",
                       MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL=f"https://shared-https:9443/realms/{stack.REALM}/protocol/openid-connect/token",
                       MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE="/run/media/license-evidence/catalog.json",
                       MEDIA_DEV_LICENSE_EVIDENCE_ROOT="/run/media/license-evidence")
        env["MEDIA_J26_REGISTRAR_SECRET_FILE"] = str(registrar_secret)
        env["MEDIA_J26_LICENSE_SOURCE"] = str(stack.MEDIA_ROOT / "examples/media-reference-pack/j07-licensed-kenney-v1/clean-reference.wav")
        for key in ("MEDIA_LIFECYCLE_FEED_TOKEN_KEY", "MEDIA_LIFECYCLE_REDACTION_KEY"):
            private[key] = secrets.token_urlsafe(48)
            private[key + "_REFERENCE"] = "secret:env:" + key
        private.update(speech_env)
        app = create(run_id + "-app", installed_image, shared, private,
                     ["--user", f"{os.getuid()}:{os.getgid()}", "-p", "127.0.0.1::8090",
                      "-v", f"{installed}:/opt/media:ro", *overlay,
                      "-v", f"{evidence}:/run/media/license-evidence:ro",
                      "-v", f"{registrar_secret}:/run/secrets/media-product-license-registrar-client-secret:ro",
                      "-v", f"{source_registrar_secret}:/run/secrets/media-license-source-registrar-client-secret:ro",
                      "-v", f"{state}/certs/trust.p12:/run/media/trust.p12:ro",
                      "--entrypoint", "/bin/sh"], "-ec",
                     f"socat TCP-LISTEN:15432,bind=127.0.0.1,reuseaddr,fork TCP:{db_name}:5432 & "
                     "exec /opt/media/bin/launcher")
        docker("network", "connect", network, app)
        docker("start", app)
        env["MEDIA_J26_DISPOSABLE_ID"] = app

        def port():
            value = docker("port", app, "8090/tcp")
            require(re.fullmatch(r"127\.0\.0\.1:[0-9]{5}", value), "unbound disposable listener")
            return int(value.split(":")[1])

        def ready():
            if docker("inspect", "--format", "{{.State.Status}}", app) != "running":
                raise RuntimeError("isolated launcher exited")
            stack._wait_media_readiness("http://127.0.0.1:" + str(port()) + "/health/ready", timeout=2)
            return True

        wait_for(ready)
        require(sql("SELECT count(*) FROM media_artifacts;") == "0", "nonempty artifact table")
        script = stack.MEDIA_ROOT / "apps/media-experience-explorer/test" / (
            "dev-isolated-voice-ui.mjs" if voice_ui else
            "dev-isolated-speech-stream.mjs" if speech_stream else "dev-isolated-owner-erasure.mjs")
        child = subprocess.Popen(["node", str(script)], env=env, stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, text=True)
        cleanup.callback(child.wait, 10)
        cleanup.callback(child.terminate)

        def step(phase, expect, **fields):
            child.stdin.write(json.dumps(dict(phase=phase, port=port(), container=app, **fields)) + "\n")
            child.stdin.flush()
            timeout = 420 if voice_ui else (300 if speech_stream else (240 if phase == "speech-create" else 100))
            require(select.select([child.stdout], [], [], timeout)[0], "owner operation timed out")
            line = child.stdout.readline(2048)
            require(line, "owner operation stopped")
            reply = json.loads(line)
            require(reply["phase"] == expect, "unexpected owner operation")
            return reply

        def inspect_speech(speech, prefix):
            require(re.fullmatch(r"[0-9a-f-]{36}", speech["artifactId"])
                    and re.fullmatch(prefix + r"[0-9a-f-]{36}", speech["requestId"])
                    and re.fullmatch(r"[0-9a-f]{64}", speech["sha256"]), "invalid speech identity")
            key = hashlib.sha256(("media-local\0" + env["MEDIA_J26_PRINCIPAL"] + "\0" + speech["requestId"]).encode()).hexdigest()
            path = "/tmp/speech/" + key
            require(docker("exec", app, "sha256sum", path + ".wav").split()[0] == speech["sha256"],
                    "speech spool bytes differ from the registered artifact")
            metadata = json.loads(docker("exec", app, "cat", path + ".json"))
            require(metadata["wavSha256"] == speech["sha256"] and metadata["lineage"]["requestId"] == speech["requestId"],
                    "speech spool metadata differs from the registered request")
            return path

        if voice_ui:
            tested = step("fresh", "voice-tested")
            clips = tested["clips"]
            require(len(clips) == 2 and all(re.fullmatch(r"[0-9a-f-]{36}", c["artifactId"])
                    and re.fullmatch(r"[0-9a-f]{64}", c["sha256"]) for c in clips), "invalid voice UI results")
            rows = json.loads(sql("SELECT json_agg(json_build_object('id',artifact_id,'sha',sha256,"
                                  "'owner',principal_id,'version',version_id)) FROM media_artifacts;"))
            require(len(rows) == 2 and {r["id"]: (r["sha"], r["version"]) for r in rows} ==
                    {c["artifactId"]: (c["sha256"], c["artifactVersionId"]) for c in clips}
                    and all(r["owner"] == env["MEDIA_J26_PRINCIPAL"] for r in rows), "voice UI artifact mismatch")
            require(versions(), "voice UI objects are absent")
            docker("restart", app)
            wait_for(ready)
            step("voice-restarted", "voice-reopened")
            require(sql("SELECT count(*) FROM media_artifacts;") == "0" and not versions(),
                    "voice UI artifacts survived erasure")
            child.stdin.close()
            require(child.wait(10) == 0, "voice UI verification failed")
            print("Hosted stock voice UI playback, exact restart readback and erasure passed.", flush=True)
            return

        if speech_stream:
            speech = step("fresh", "speech-created")
            path = inspect_speech(speech, "j26-stream-")
            row = json.loads(sql("SELECT row_to_json(a) FROM media_artifacts a;"))
            require(row["artifact_id"] == speech["artifactId"] and row["sha256"] == speech["sha256"]
                    and row["principal_id"] == env["MEDIA_J26_PRINCIPAL"], "speech artifact identity mismatch")
            def object_inventory():
                return sorted((o["Key"], o["VersionId"], o["Size"], o["ETag"]) for o in versions())
            before = object_inventory()
            require(before, "speech object is absent")
            docker("restart", app)
            wait_for(ready)
            tested = step("speech-restarted", "speech-tested")
            require([r["clients"] for r in tested["outcomes"]] == [1, 16, 64], "incomplete stream schedule")
            require(json.loads(sql("SELECT row_to_json(a) FROM media_artifacts a;")) == row,
                    "stream replay changed the registered artifact")
            require(object_inventory() == before, "stream replay changed object versions")
            step("speech-erase", "speech-erased")
            docker("exec", app, "test", "!", "-e", path + ".wav")
            docker("exec", app, "test", "!", "-e", path + ".json")
            require(sql("SELECT count(*) FROM media_artifacts;") == "0" and not versions(),
                    "speech artifact or object survived erasure")
            child.stdin.close()
            require(child.wait(10) == 0, "speech stream verification failed")
            print("Isolated speech stream replay, restart, denial and erasure passed.", json.dumps(tested["outcomes"]), flush=True)
            return

        plan = step("fresh", "planned")
        row = sql("SELECT row_to_json(a) FROM media_artifacts a;")
        artifact = json.loads(row)
        require(artifact["tenant_id"] == "media-local" and artifact["principal_id"] == env["MEDIA_J26_PRINCIPAL"]
                and artifact["artifact_id"] == plan["artifactId"] and artifact["sha256"] == plan["sha256"]
                and artifact["legal_hold"] is False and artifact["size_bytes"] == 1024, "artifact identity mismatch")
        # Keep the two snapshots only on this generated database container's tmpfs.
        # Neither restored database is connected to a Media listener.
        def snapshot(name):
            docker("exec", db, "pg_dump", "-U", "postgres", "-Fc", "-f", "/dev/shm/" + name, "postgres")

        def restore(name):
            docker("exec", db, "createdb", "-U", "postgres", name)
            docker("exec", db, "pg_restore", "--exit-on-error", "-U", "postgres",
                   "-d", name, "/dev/shm/" + name)
            return json.loads(sql(restore_inventory, name))

        restore_inventory = """
            SELECT json_build_object(
              'journal', COALESCE((SELECT json_agg(json_build_array(tenant_id,artifact_id,
                erasure_id,kind,sha256,erased_at)) FROM media_erasure_tombstones), '[]'),
              'artifacts', COALESCE((SELECT json_agg(json_build_array(tenant_id,artifact_id))
                FROM media_artifacts), '[]'),
              'copies', COALESCE((SELECT json_agg(json_build_array(tenant_id,artifact_id))
                FROM (
                  SELECT tenant_id,artifact_id FROM media_dev_artifact_versions
                  UNION ALL SELECT tenant_id,source_artifact_id FROM media_transcript_revisions
                  UNION ALL SELECT tenant_id,source_artifact_id FROM media_caption_registrations
                  UNION ALL SELECT tenant_id,artifact_id FROM media_delivery_operations
                  UNION ALL SELECT tenant_id,artifact_id FROM media_upload_sessions
                  UNION ALL SELECT tenant_id,derived_artifact_id FROM media_artifact_lineage
                  UNION ALL SELECT tenant_id,source_artifact_id FROM media_artifact_lineage
                ) AS copies), '[]'));
        """
        snapshot("before_erasure")
        copies = versions()
        require(copies and all(o["Size"] == 1024 for o in copies), "unexpected object inventory")
        for obj in copies:
            digest = docker("exec", s3, "python", "-c",
                            "import boto3,hashlib,sys; "
                            "s=boto3.client('s3',endpoint_url='http://127.0.0.1:4566',region_name='us-east-1',"
                            "aws_access_key_id='test',aws_secret_access_key='test'); "
                            "r=s.get_object(Bucket=sys.argv[1],Key=sys.argv[2],VersionId=sys.argv[3]); "
                            "print(hashlib.sha256(r['Body'].read()).hexdigest())", bucket, obj["Key"], obj["VersionId"])
            require(digest == plan["sha256"], "wrong stored bytes")
        print("Confirmed exact single generated artifact and no blocking holds.", flush=True)
        step("verified", "held", artifactId=plan["artifactId"], sha256=plan["sha256"])
        def exact_keys(inventory):
            return sorted((o["Key"], o["VersionId"], o["Size"], o["ETag"]) for o in inventory)

        require(exact_keys(versions()) == exact_keys(copies), "held erasure changed object versions")
        require(json.loads(sql("SELECT row_to_json(a) FROM media_artifacts a;")) == dict(artifact, legal_hold=True),
                "held erasure changed the artifact")
        require(sql("SELECT count(*) FROM media_erasure_operations;") == "0",
                "held erasure started an operation")
        print("Confirmed temporary hold blocked erasure without changing inventory.", flush=True)
        step("release", "completed")
        require(not versions(), "retained object versions were not erased")
        require(not json.loads(objects("list-multipart-uploads", "--bucket", bucket)).get("Uploads"),
                "multipart upload retained after erasure")
        require(sql("SELECT count(*) FROM media_artifacts; SELECT count(*) FROM media_upload_sessions;"
                    "SELECT count(*) FROM media_upload_chunks; SELECT requested_assurance || ':' || state "
                    "FROM media_erasure_operations; SELECT count(*) FROM media_erasure_tombstones;")
                == "0\n0\n0\nOIDC_VERIFIED:COMPLETED\n1", "incomplete erasure or wrong assurance")
        # Exercise the existing restore guard with the exact previous row. Always roll back the probe.
        require(re.fullmatch("[0-9a-f-]{36}", plan["artifactId"]), "unexpected identifier")
        statement = """BEGIN;
        DO $probe$ BEGIN
          BEGIN
            INSERT INTO media_artifacts SELECT * FROM json_populate_record(NULL::media_artifacts,
              convert_from(decode('%s','hex'),'UTF8')::json);
            RAISE EXCEPTION 'erased identity was restored';
          EXCEPTION WHEN check_violation THEN
            IF SQLERRM <> 'Cannot restore an erased Media artifact identity' THEN RAISE; END IF;
          END;
        END $probe$;
        ROLLBACK;""" % row.encode().hex()
        sql(statement)
        snapshot("after_erasure")
        journal = json.loads(sql(restore_inventory))["journal"]
        require(len(journal) == 1 and journal[0][:3] == ["media-local", plan["artifactId"], plan["erasureId"]]
                and journal[0][4] == plan["sha256"], "wrong independent journal identity")
        stale = restore("before_erasure")
        require(stale["artifacts"] == [["media-local", plan["artifactId"]]]
                and check_restore_candidate(journal, stale) == "MISSING_TOMBSTONE",
                "pre-erasure rollback was not blocked")
        clean = restore("after_erasure")
        require(clean["artifacts"] == [] and check_restore_candidate(journal, clean) == "METADATA_COMPATIBLE",
                "post-erasure restore did not preserve the journal")
        print("Quarantined database restores rejected the old snapshot and preserved the new tombstone.", flush=True)
        docker("restart", app)
        wait_for(ready)
        step("restarted", "confirmed")
        require(not versions(), "recovery verification failed")
        require(sql("SELECT count(*) FROM media_artifacts;") == "0", "unexpected restoration")
        uploaded = step("revoke-license", "license-uploaded")
        require(re.fullmatch(r"[0-9a-f-]{36}", uploaded["artifactId"])
                and uploaded["sha256"] == "4b79d476123db27bbac38735fa59e8dbb13b4ad8317317990650a21851484a4e",
                "unexpected licensed artifact")
        licensed = json.loads(sql("SELECT row_to_json(a) FROM media_artifacts a WHERE tenant_id='media-local' "
                                  "AND artifact_id='" + uploaded["artifactId"] + "';"))
        require(licensed["principal_id"] == env["MEDIA_J26_PRINCIPAL"]
                and licensed["sha256"] == uploaded["sha256"], "licensed artifact owner mismatch")
        try:
            derived = step("license-version", "license-derived", version=licensed["version_id"])
        except stack.StackError:
            # Report only counts and purpose, never media bytes, credentials or request payloads.
            inventory = json.loads(sql("SELECT json_agg(json_build_object('purpose', "
                                       "metadata_json::jsonb->>'purpose', 'count', n)) FROM "
                                       "(SELECT metadata_json, count(*) n FROM media_artifacts "
                                       "GROUP BY metadata_json) grouped;"))
            print("Derivative failure database inventory:", inventory, flush=True)
            raise
        require(derived["artifactId"] == uploaded["artifactId"]
                and re.fullmatch(r"[0-9a-f-]{36}", derived["derivativeId"])
                and re.fullmatch(r"[0-9a-f]{64}", derived["derivativeSha256"]), "invalid derivative binding")
        tree_ids = {uploaded["artifactId"], derived["derivativeId"]}
        require(len(tree_ids) == 2, "duplicate derivative identity")
        tree_rows = json.loads(sql("SELECT json_agg(json_build_object('id',artifact_id,'sha',sha256)) "
                                   "FROM media_artifacts;"))
        require({row["id"]: row["sha"] for row in tree_rows} == {
            uploaded["artifactId"]: uploaded["sha256"], derived["derivativeId"]: derived["derivativeSha256"]},
            "unexpected derivative database inventory")
        tree_objects = versions()
        object_digests = set()
        for obj in tree_objects:
            digest = docker("exec", s3, "python", "-c",
                            "import boto3,hashlib,sys; "
                            "s=boto3.client('s3',endpoint_url='http://127.0.0.1:4566',region_name='us-east-1',"
                            "aws_access_key_id='test',aws_secret_access_key='test'); "
                            "r=s.get_object(Bucket=sys.argv[1],Key=sys.argv[2],VersionId=sys.argv[3]); "
                            "print(hashlib.sha256(r['Body'].read()).hexdigest())", bucket, obj["Key"], obj["VersionId"])
            object_digests.add(digest)
        require(object_digests == {uploaded["sha256"], derived["derivativeSha256"]},
                "unexpected derivative object inventory")
        snapshot("before_tree_erasure")
        step("confirm-derived", "license-revoked")
        step("confirm-license-erasure", "license-erased")
        require(not versions(), "derivative object versions survived erasure")
        clean_tree = json.loads(sql(restore_inventory))
        require(clean_tree["artifacts"] == [] and not any(
            row[1] in tree_ids for row in clean_tree["copies"]), "derivative database copies survived erasure")
        tree_journal = clean_tree["journal"]
        require(tree_ids.issubset({row[1] for row in tree_journal}), "missing derivative tombstone")
        stale_tree = restore("before_tree_erasure")
        require({row[1] for row in stale_tree["artifacts"]} == tree_ids
                and check_restore_candidate(tree_journal, stale_tree) == "MISSING_TOMBSTONE",
                "pre-tree-erasure restore was not blocked")
        if speech_spool:
            speech = step("speech-create", "speech-created")
            path = inspect_speech(speech, "j26-speech-")
            step("speech-erase", "speech-erased")
            docker("exec", app, "test", "!", "-e", path + ".wav")
            docker("exec", app, "test", "!", "-e", path + ".json")
            require(sql("SELECT count(*) FROM media_artifacts;") == "0" and not versions(),
                    "speech artifact or object survived erasure")
            print("Confirmed stock speech spool bytes and exact absence after durable erasure.", flush=True)
        child.stdin.close()
        require(child.wait(10) == 0 and not versions(), "license revocation verification failed")
        print("J-26 isolated owner erasure passed. OIDC verified, version inventory empty, "
              "partial restore rejected, receipt replay confirmed and catalog license revoked.")

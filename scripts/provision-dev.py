"""Provision isolated development TLS/JWT/database secrets without installing a CA globally."""
import argparse
import os
from pathlib import Path
import secrets
import subprocess


def main():
    if os.name != "nt":
        os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=Path(".runtime"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--keytool", default="keytool")
    parser.add_argument("--skip-identities", action="store_true")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    destination = args.output.resolve()
    if destination.exists():
        raise SystemExit("Provisioning output already exists; use a new directory for rotation.")
    certs, credentials = destination / "certs", destination / "secrets"
    certs.mkdir(parents=True)
    credentials.mkdir()
    password = secrets.token_urlsafe(32)
    environment = dict(os.environ, KRAM_CERT_PASSWORD=password)
    flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}

    def run(command):
        result = subprocess.run(command, env=environment, text=True, capture_output=True, **flags)
        if result.returncode:
            raise RuntimeError(f"{command[0]} failed: {result.stderr}")
        return result.stdout

    def keytool(*arguments):
        return run([args.keytool, *map(str, arguments)])

    protection = ["-storetype", "PKCS12", "-storepass:env", "KRAM_CERT_PASSWORD"]
    ca = certs / "ca.p12"
    keytool("-genkeypair", "-alias", "ca", "-keyalg", "RSA", "-keysize", "3072", "-dname", "CN=Kram Development CA", "-validity", "3650", "-ext", "BC=ca:true", "-ext", "KU=keyCertSign,cRLSign", "-keystore", ca, *protection)
    keytool("-exportcert", "-rfc", "-alias", "ca", "-keystore", ca, "-file", certs / "ca.crt", *protection)
    for identity in ("server", "local-worker", "operator"):
        store = certs / f"{identity}.p12"
        sans = "DNS:localhost,DNS:server,DNS:kram-api,DNS:kram-api.default.svc,IP:127.0.0.1" if identity == "server" else f"DNS:{identity}"
        keytool("-genkeypair", "-alias", identity, "-keyalg", "RSA", "-keysize", "3072", "-dname", f"CN={identity}", "-validity", "365", "-keystore", store, *protection)
        keytool("-certreq", "-alias", identity, "-keystore", store, "-file", certs / f"{identity}.csr", *protection)
        keytool("-gencert", "-rfc", "-alias", "ca", "-keystore", ca, "-infile", certs / f"{identity}.csr", "-outfile", certs / f"{identity}.crt", "-validity", "365", "-ext", f"SAN={sans}", "-ext", "EKU=serverAuth,clientAuth" if identity == "server" else "EKU=clientAuth", "-ext", "KU=digitalSignature,keyEncipherment", *protection)
        keytool("-importcert", "-noprompt", "-alias", "ca", "-keystore", store, "-file", certs / "ca.crt", *protection)
        keytool("-importcert", "-alias", identity, "-keystore", store, "-file", certs / f"{identity}.crt", *protection)
    keytool("-importcert", "-noprompt", "-alias", "ca", "-keystore", certs / "trust.p12", "-file", certs / "ca.crt", *protection)
    (credentials / "tls-password").write_text(password, encoding="utf-8")
    (credentials / "db-password").write_text(secrets.token_urlsafe(32), encoding="utf-8")
    (credentials / "revocations.txt").touch()
    if not args.skip_identities:
        classpath = os.pathsep.join([str(root / "kram-server/target/classes"), str(root / "kram-server/target/lib/*")])
        java = [args.java, "-cp", classpath, "io.kram.security.IdentityTool"]
        run([*java, "generate", str(credentials)])
        for identity, kind, scopes in (("operator", "human", "kram:admin"), ("local-worker", "worker", "worker:register workflow:read task:claim task:act")):
            token = run([*java, "token", str(credentials / "jwt-private.jwk"), identity, kind, scopes, "86400"])
            (credentials / ("admin-token" if identity == "operator" else "worker-token")).write_text(token.strip(), encoding="utf-8")
    # POSIX permissions; Windows users retain their workspace ACL. Never install the CA into system trust.
    if os.name != "nt":
        destination.chmod(0o700)
        for file in destination.rglob("*"):
            if file.is_file():
                file.chmod(0o600)
        shared = ["db-password", "tls-password", "jwks.json", "worker-token", "revocations.txt"]
        for name in shared:
            if (credentials / name).exists():
                (credentials / name).chmod(0o640)
        for name in ("server.p12", "local-worker.p12", "trust.p12"):
            (certs / name).chmod(0o640)
    print(f"Development certificates and secrets created under {destination}")


if __name__ == "__main__":
    main()

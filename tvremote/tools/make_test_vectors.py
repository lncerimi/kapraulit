"""Regenerates the pairing test vectors with the androidtvremote2 reference algorithm.

Usage: python3 -I make_test_vectors.py <androidtvremote2 src dir> <output dir>
The hash below is copied from androidtvremote2/pairing.py (async_finish_pairing) so the
Kotlin port is checked against the reference, not against itself.
"""
import hashlib, json, sys
sys.path.insert(0, sys.argv[1])
from androidtvremote2.certificate_generator import generate_selfsigned_cert
from cryptography import x509
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.serialization import pkcs12

out = sys.argv[2]

def int_to_bytes(v):
    return v.to_bytes((v.bit_length() + 7) // 8, "big")

def make(name):
    cert_pem, key_pem = generate_selfsigned_cert(name)
    cert = x509.load_pem_x509_certificate(cert_pem)
    key = serialization.load_pem_private_key(key_pem, None)
    open(f"{out}/{name}.p12", "wb").write(
        pkcs12.serialize_key_and_certificates(name.encode(), key, cert, None,
                                              serialization.BestAvailableEncryption(b"test")))
    return cert

client, server = make("client"), make("server")
cn, sn = client.public_key().public_numbers(), server.public_key().public_numbers()
secret_part = "A1B2"
h = hashlib.sha256()
for part in (cn.n, cn.e, sn.n, sn.e):
    h.update(int_to_bytes(part))
h.update(bytes.fromhex(secret_part))
digest = h.digest()
code = f"{digest[0]:02X}{secret_part}"
json.dump({"code": code, "secret_hex": digest.hex()}, open(f"{out}/pairing_vector.json", "w"), indent=1)
print(code, digest.hex())

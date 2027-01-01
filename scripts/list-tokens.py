#!/usr/bin/env python3
"""Lists what is plugged in, by a PKCS#11 library, for build-apk.sh and sign-release.sh.

Usage: scripts/list-tokens.py [--certificate <SHA-256>] <library>

Prints a line for each token that is set up, and one for each certificate that it shows without a PIN, with tabs:

    token <place> <label>, serial number <number>
    certificate <place> <SHA-256> <label>

The place is that of its slot among all slots, from 0, with those that have nothing in them. Java calls it slotListIndex.
With --certificate, it prints only that certificate, as PEM.

It can't send a PIN: it never logs in, and only reads. So it costs no attempt, whatever is plugged in.
"""
import argparse
import ctypes
import hashlib
import ssl
import sys
from ctypes import POINTER, Structure, byref, c_char, c_ubyte, c_ulong, c_void_p

TOKEN_INITIALIZED = 0x400  # CKF_TOKEN_INITIALIZED
SERIAL_SESSION = 0x4  # CKF_SERIAL_SESSION
CLASS, LABEL, VALUE = 0x0, 0x3, 0x11  # CKA_CLASS, CKA_LABEL, CKA_VALUE
CERTIFICATE = 0x1  # CKO_CERTIFICATE
UNAVAILABLE = c_ulong(-1).value

# Their places in CK_FUNCTION_LIST, after the version.
FUNCTIONS = {
    "C_Initialize": 0, "C_Finalize": 1, "C_GetSlotList": 4, "C_GetTokenInfo": 6, "C_OpenSession": 12,
    "C_CloseSession": 13, "C_GetAttributeValue": 24, "C_FindObjectsInit": 26, "C_FindObjects": 27,
    "C_FindObjectsFinal": 28,
}


class TokenInfo(Structure):
    _fields_ = [
        ("label", c_char * 32), ("manufacturer", c_char * 32), ("model", c_char * 16), ("serial", c_char * 16),
        ("flags", c_ulong), ("counts", c_ulong * 10), ("versions", c_ubyte * 4), ("time", c_char * 16),
    ]


class Attribute(Structure):
    _fields_ = [("type", c_ulong), ("value", c_void_p), ("length", c_ulong)]


class FunctionList(Structure):
    _fields_ = [("version", c_ubyte * 2), ("functions", c_void_p * 68)]


class Library:
    def __init__(self, path):
        library = ctypes.CDLL(path)
        listed = POINTER(FunctionList)()
        library.C_GetFunctionList.restype = c_ulong
        if library.C_GetFunctionList(byref(listed)) != 0:
            raise OSError(f"{path} doesn't say what it can do")
        self.functions = listed.contents.functions

    def call(self, name, *arguments):
        result = ctypes.CFUNCTYPE(c_ulong)(self.functions[FUNCTIONS[name]])(*arguments)
        if result != 0:
            raise OSError(f"{name} failed with 0x{result:x}")


def text(value):
    """As one word of a line."""
    return " ".join(value.decode("utf-8", "replace").split())


def attribute(library, session, item, kind):
    """The bytes of an attribute, or None when the token doesn't show it."""
    wanted = Attribute(kind, None, 0)
    try:
        library.call("C_GetAttributeValue", session, item, byref(wanted), c_ulong(1))
        if wanted.length == UNAVAILABLE:
            return None
        content = ctypes.create_string_buffer(max(wanted.length, 1))
        wanted.value = ctypes.cast(content, c_void_p)
        library.call("C_GetAttributeValue", session, item, byref(wanted), c_ulong(1))
        return content.raw[:wanted.length]
    except OSError:
        return None


def slots(library, with_token):
    """The numbers of the slots: of those with a token, or of all."""
    count = c_ulong()
    library.call("C_GetSlotList", c_ubyte(with_token), None, byref(count))
    found = (c_ulong * max(count.value, 1))()
    count.value = len(found)
    library.call("C_GetSlotList", c_ubyte(with_token), found, byref(count))
    return found[:count.value]


def certificates(library, slot):
    session = c_ulong()
    library.call("C_OpenSession", slot, c_ulong(SERIAL_SESSION), None, None, byref(session))
    try:
        kind = c_ulong(CERTIFICATE)
        wanted = Attribute(CLASS, ctypes.cast(ctypes.pointer(kind), c_void_p), ctypes.sizeof(kind))
        library.call("C_FindObjectsInit", session, byref(wanted), c_ulong(1))
        items = []
        while True:
            item, count = c_ulong(), c_ulong()
            library.call("C_FindObjects", session, byref(item), c_ulong(1), byref(count))
            if count.value == 0:
                break
            items.append(item)
        library.call("C_FindObjectsFinal", session)
        for item in items:
            value = attribute(library, session, item, VALUE)
            if value:
                yield value, text(attribute(library, session, item, LABEL) or b"")
    finally:
        library.call("C_CloseSession", session)


def main(path, wanted):
    library = Library(path)
    library.call("C_Initialize", None)
    try:
        everything = slots(library, False)
        for number in slots(library, True):
            slot, info = c_ulong(number), TokenInfo()
            library.call("C_GetTokenInfo", slot, byref(info))
            if not info.flags & TOKEN_INITIALIZED:
                continue
            place = everything.index(number)
            found = sorted((hashlib.sha256(value).hexdigest(), label, value) for value, label in certificates(library, slot))
            if wanted is None:
                print("token", place, f"{text(info.label)}, serial number {text(info.serial)}", sep="\t")
                for digest, label, _ in found:
                    print("certificate", place, digest, label, sep="\t")
            for digest, _, value in found:
                if digest == wanted:
                    print(ssl.DER_cert_to_PEM_cert(value), end="")
                    return
        if wanted is not None:
            raise ValueError(f"No token shows the certificate {wanted}")
    finally:
        library.call("C_Finalize", None)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--certificate", metavar="SHA-256")
    parser.add_argument("library")
    options = parser.parse_args()
    try:
        main(options.library, options.certificate)
    except (OSError, AttributeError, ValueError) as error:
        sys.exit(str(error))

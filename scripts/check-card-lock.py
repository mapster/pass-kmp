#!/usr/bin/python3
"""Tells whether an OpenPGP card is unlocked, so that any program could decrypt with it without the PIN.

It sends no PIN, costs no attempt and changes nothing. It asks the card to decrypt two bytes that aren't a message. A
locked card refuses since there is no PIN (6982), and an unlocked one since the bytes are wrong. That also works on a
YubiKey whose firmware can't tell whether the PIN was verified. Turn off touch for decryption first.

It does so twice: as the card was left by the program before, and after choosing the OpenPGP application again, as most
programs do. That may itself lock the card, so copy something again before the next run.

It uses python3-pyscard, which ykman also needs.
"""
import sys

from smartcard.scard import (
    SCARD_LEAVE_CARD, SCARD_PCI_T0, SCARD_PCI_T1, SCARD_PROTOCOL_T0, SCARD_PROTOCOL_T1, SCARD_S_SUCCESS,
    SCARD_SCOPE_USER, SCARD_SHARE_SHARED, SCardConnect, SCardDisconnect, SCardEstablishContext, SCardGetErrorMessage,
    SCardListReaders, SCardReleaseContext, SCardTransmit,
)

SELECT_OPENPGP = [0x00, 0xA4, 0x04, 0x00, 0x06, 0xD2, 0x76, 0x00, 0x01, 0x24, 0x01]
DECIPHER_JUNK = [0x00, 0x2A, 0x80, 0x86, 0x02, 0x00, 0x01, 0x00]

PIN_NEEDED = 0x6982
# Nothing that can decrypt is chosen on the card, as after a reset.
NO_SUCH_COMMAND = (0x6D00, 0x6E00)


def ok(result, *values):
    if result != SCARD_S_SUCCESS:
        sys.exit(f"PC/SC: {SCardGetErrorMessage(result)}")
    return values[0] if values else None


def status(card, protocol, apdu):
    pci = SCARD_PCI_T1 if protocol == SCARD_PROTOCOL_T1 else SCARD_PCI_T0
    response = ok(*SCardTransmit(card, pci, apdu))
    return response[-2] << 8 | response[-1]


def main():
    context = ok(*SCardEstablishContext(SCARD_SCOPE_USER))
    found = False
    try:
        for reader in ok(*SCardListReaders(context, [])):
            result, card, protocol = SCardConnect(
                context, reader, SCARD_SHARE_SHARED, SCARD_PROTOCOL_T0 | SCARD_PROTOCOL_T1)
            if result != SCARD_S_SUCCESS:
                print(f"{reader}: {SCardGetErrorMessage(result)}")
                continue
            try:
                left = status(card, protocol, DECIPHER_JUNK)
                if status(card, protocol, SELECT_OPENPGP) != 0x9000:
                    print(f"{reader}: no OpenPGP application")
                    continue
                found = True
                chosen = status(card, protocol, DECIPHER_JUNK)
            finally:
                SCardDisconnect(card, SCARD_LEAVE_CARD)
            is_locked = left in (PIN_NEEDED, *NO_SUCH_COMMAND) and chosen == PIN_NEEDED
            print(f"{reader}: {'LOCKED' if is_locked else 'UNLOCKED'} (as it was left {left:04X}, "
                  f"chosen again {chosen:04X})")
    finally:
        SCardReleaseContext(context)
    if not found:
        sys.exit("No OpenPGP card was found.")


main()

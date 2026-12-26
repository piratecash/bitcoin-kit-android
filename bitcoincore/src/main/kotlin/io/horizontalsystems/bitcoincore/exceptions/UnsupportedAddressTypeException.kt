package io.horizontalsystems.bitcoincore.exceptions

/** A well-formed address of a type the wallet cannot pay to yet (SegWit v2+, e.g. P2MR). */
class UnsupportedAddressTypeException : AddressFormatException("Witness v2+ addresses (P2MR) are not supported yet")

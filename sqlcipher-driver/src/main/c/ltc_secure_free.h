/* Force-included into LibTomCrypt, which frees HMAC/PBKDF2 buffers holding the key without wiping them. */
void ltc_secure_free(void *p);

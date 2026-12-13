#include "common.hpp"

#include <wincred.h>

using namespace jcn;

uint32_t jcn_secret_store(const uint16_t* target, const uint16_t* secret, uint32_t length) {
    if (!valid(target) || (!secret && length != 0)) return ERROR_INVALID_PARAMETER;
    if (static_cast<uint64_t>(length) * sizeof(wchar_t) > CRED_MAX_CREDENTIAL_BLOB_SIZE) return ERROR_BAD_LENGTH;
    CREDENTIALW credential{};
    credential.Type = CRED_TYPE_GENERIC;
    credential.TargetName = const_cast<LPWSTR>(wide(target));
    credential.UserName = const_cast<LPWSTR>(L"JCommander");
    credential.Persist = CRED_PERSIST_LOCAL_MACHINE;
    credential.CredentialBlobSize = length * static_cast<DWORD>(sizeof(wchar_t));
    // The blob stays in the caller's buffer, which the caller wipes.
    credential.CredentialBlob = reinterpret_cast<LPBYTE>(const_cast<uint16_t*>(secret));
    return CredWriteW(&credential, 0) ? ERROR_SUCCESS : GetLastError();
}

uint32_t jcn_secret_load(const uint16_t* target, uint16_t* secret, uint32_t capacity, uint32_t* length) {
    if (!length) return ERROR_INVALID_PARAMETER;
    *length = 0;
    if (!valid(target) || (!secret && capacity != 0)) return ERROR_INVALID_PARAMETER;
    PCREDENTIALW credential = nullptr;
    if (!CredReadW(wide(target), CRED_TYPE_GENERIC, 0, &credential)) return GetLastError();
    const uint32_t units = credential->CredentialBlobSize / static_cast<DWORD>(sizeof(wchar_t));
    uint32_t status = ERROR_SUCCESS;
    *length = units;
    if (capacity < units) {
        status = ERROR_MORE_DATA;
    } else if (units > 0) {
        memcpy(secret, credential->CredentialBlob, static_cast<size_t>(units) * sizeof(wchar_t));
    }
    if (credential->CredentialBlob && credential->CredentialBlobSize > 0) {
        SecureZeroMemory(credential->CredentialBlob, credential->CredentialBlobSize);
    }
    CredFree(credential);
    return status;
}

uint32_t jcn_secret_remove(const uint16_t* target) {
    if (!valid(target)) return ERROR_INVALID_PARAMETER;
    return CredDeleteW(wide(target), CRED_TYPE_GENERIC, 0) ? ERROR_SUCCESS : GetLastError();
}

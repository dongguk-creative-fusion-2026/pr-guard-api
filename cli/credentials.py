"""Per-API-origin native credentials. Never persist bearer tokens in configuration files."""
import hashlib
import os

if os.name == "nt":
    import ctypes
    from ctypes import wintypes

    class Credential(ctypes.Structure):
        _fields_ = [
            ("Flags", wintypes.DWORD), ("Type", wintypes.DWORD), ("TargetName", wintypes.LPWSTR),
            ("Comment", wintypes.LPWSTR), ("LastWritten", wintypes.FILETIME),
            ("CredentialBlobSize", wintypes.DWORD), ("CredentialBlob", ctypes.c_void_p),
            ("Persist", wintypes.DWORD), ("AttributeCount", wintypes.DWORD),
            ("Attributes", ctypes.c_void_p), ("TargetAlias", wintypes.LPWSTR), ("UserName", wintypes.LPWSTR),
        ]

    advapi = ctypes.WinDLL("Advapi32", use_last_error=True)
    credential_ptr = ctypes.POINTER(Credential)
    advapi.CredReadW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.POINTER(credential_ptr)]
    advapi.CredWriteW.argtypes = [credential_ptr, wintypes.DWORD]
    advapi.CredDeleteW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD]
    advapi.CredFree.argtypes = [ctypes.c_void_p]
    advapi.CredFree.restype = None


def _keyring():
    # Public sandbox requests need no native credential store.
    try:
        import keyring
    except ImportError as exc:
        raise OSError("keyring is unavailable") from exc
    return keyring


class Credentials:
    def __init__(self, origin):
        self.service = "PRGuard/" + hashlib.sha256(origin.encode()).hexdigest()

    def get(self, name):
        if os.name != "nt":
            return _keyring().get_password(self.service, name)
        ptr = credential_ptr()
        if not advapi.CredReadW(self.service + "/" + name, 1, 0, ctypes.byref(ptr)):
            if ctypes.get_last_error() == 1168:
                return None
            raise ctypes.WinError(ctypes.get_last_error())
        try:
            return ctypes.string_at(ptr.contents.CredentialBlob, ptr.contents.CredentialBlobSize).decode()
        finally:
            advapi.CredFree(ptr)

    def set(self, name, value):
        if os.name != "nt":
            _keyring().set_password(self.service, name, value)
            return
        raw = value.encode()
        buffer = ctypes.create_string_buffer(raw)
        entry = Credential(Type=1, TargetName=self.service + "/" + name, CredentialBlobSize=len(raw),
                           CredentialBlob=ctypes.cast(buffer, ctypes.c_void_p), Persist=2, UserName=name)
        if not advapi.CredWriteW(ctypes.byref(entry), 0):
            raise ctypes.WinError(ctypes.get_last_error())

    def delete(self, name):
        if os.name != "nt":
            if self.get(name) is not None:
                _keyring().delete_password(self.service, name)
            return
        if not advapi.CredDeleteW(self.service + "/" + name, 1, 0) and ctypes.get_last_error() != 1168:
            raise ctypes.WinError(ctypes.get_last_error())

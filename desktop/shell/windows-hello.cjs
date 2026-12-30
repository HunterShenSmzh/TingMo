'use strict'

const { execFile } = require('node:child_process')
const { join } = require('node:path')
const { promisify } = require('node:util')
const execute = promisify(execFile)

// IUserConsentVerifierInterop binds the native verification dialog to our HWND.
// Use the SDK's IAsyncOperation<UserConsentVerificationResult> IID and wait on
// IAsyncInfo. Only the terminal Verified result may open the application.
// The helper receives the window handle via the child environment. No book data,
// credentials, or caller-supplied code are sent to PowerShell.
const source = String.raw`
$ErrorActionPreference='Stop'
try {
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Threading;
public static class TingMoConsent {
  [DllImport("combase.dll", ExactSpelling=true)]
  static extern int RoInitialize(int type);
  [DllImport("combase.dll", ExactSpelling=true, CharSet=CharSet.Unicode)]
  static extern int WindowsCreateString(string text, int n, out IntPtr value);
  [DllImport("combase.dll", ExactSpelling=true)]
  static extern int WindowsDeleteString(IntPtr value);
  [DllImport("combase.dll", ExactSpelling=true)]
  static extern int RoGetActivationFactory(IntPtr classId, ref Guid iid, [MarshalAs(UnmanagedType.Interface)]out IVerifier result);
  [ComImport, Guid("af4f3f91-564c-4ddc-b8b5-973447627c65"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
  interface IAvailability {
    void GetIids(); void GetRuntimeClassName(); void GetTrustLevel();
    void CheckAvailabilityAsync([MarshalAs(UnmanagedType.Interface)]out ICheck op);
  }
  [ComImport, Guid("ddd384f3-d818-5d83-ab4b-32119c28587c"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
  interface ICheck {
    void GetIids(); void GetRuntimeClassName(); void GetTrustLevel();
    void SetCompleted(); void GetCompleted(); void GetResults(out int result);
  }
  [ComImport, Guid("39e050c3-4e74-441a-8dc0-b81104df949c"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
  interface IVerifier {
    void GetIids(); void GetRuntimeClassName(); void GetTrustLevel();
    void RequestVerificationForWindowAsync(IntPtr hwnd, IntPtr message, ref Guid iid, [MarshalAs(UnmanagedType.Interface)]out IResult result);
  }
  [ComImport, Guid("fd596ffd-2318-558f-9dbe-d21df43764a5"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
  interface IResult {
    void GetIids(); void GetRuntimeClassName(); void GetTrustLevel();
    void SetCompleted(); void GetCompleted(); void GetResults(out int result);
  }
  [ComImport, Guid("00000036-0000-0000-c000-000000000046"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
  interface IInfo {
    void GetIids(); void GetRuntimeClassName(); void GetTrustLevel();
    void GetId(); void GetStatus(out int status);
  }
  static IntPtr HString(string s) {
    IntPtr ptr;
    Marshal.ThrowExceptionForHR(WindowsCreateString(s,s.Length,out ptr));
    return ptr;
  }
  public static string Run(long handle) {
    int hr = RoInitialize(0);
    if (hr < 0 && hr != unchecked((int)0x80010106)) Marshal.ThrowExceptionForHR(hr);
    IntPtr cls=HString("Windows.Security.Credentials.UI.UserConsentVerifier");
    IVerifier factory;
    Guid iid=typeof(IVerifier).GUID;
    try { Marshal.ThrowExceptionForHR(RoGetActivationFactory(cls,ref iid,out factory)); }
    finally { WindowsDeleteString(cls); }
    if (handle==0) {
      ICheck check;
      ((IAvailability)factory).CheckAvailabilityAsync(out check);
      var status=(IInfo)check;
      int value;
      do { Thread.Sleep(80); status.GetStatus(out value); } while(value==0);
      if(value!=1) return "unavailable";
      check.GetResults(out value);
      return value>=0 && value<=4 ? "supported" : "unavailable";
    }
    IntPtr message=HString("验证身份以访问听墨");
    IResult op;
    iid=typeof(IResult).GUID;
    try { factory.RequestVerificationForWindowAsync(new IntPtr(handle),message,ref iid,out op); }
    finally { WindowsDeleteString(message); }
    int state;
    var info=(IInfo)op;
    do { Thread.Sleep(80); info.GetStatus(out state); } while (state==0);
    if (state!=1) return "cancelled";
    int result;
    op.GetResults(out result);
    if (result==0) return "verified";
    return result==6 ? "cancelled" : "unavailable";
  }
}
'@
[Console]::WriteLine([TingMoConsent]::Run([long]$env:TINGMO_WINDOW_HANDLE))
} catch { [Console]::WriteLine("unavailable") }
`
async function run(handle, exec = execute) {
  if (process.platform !== 'win32' || !(handle >= 0n)) return 'unavailable'
  try {
    const program = join(
      process.env.SystemRoot,
      'System32',
      'WindowsPowerShell',
      'v1.0',
      'powershell.exe',
    )
    const { stdout } = await exec(
      program,
      [
        '-NoProfile',
        '-NonInteractive',
        '-STA',
        '-EncodedCommand',
        Buffer.from(source, 'utf16le').toString('base64'),
      ],
      {
        windowsHide: true,
        shell: false,
        timeout: 100000,
        maxBuffer: 32768,
        env: {
          SystemRoot: process.env.SystemRoot,
          WINDIR: process.env.SystemRoot,
          TEMP: process.env.TEMP,
          TMP: process.env.TMP,
          TINGMO_WINDOW_HANDLE: String(handle),
        },
      },
    )
    return stdout.trim()
  } catch {
    return 'unavailable'
  }
}

async function verify(win) {
  if (win.isDestroyed()) return false
  const bytes = win.getNativeWindowHandle()
  const handle = bytes.length === 8 ? bytes.readBigUInt64LE() : BigInt(bytes.readUInt32LE())
  if (!handle) return false
  const result = await run(handle)
  if (result === 'unavailable')
    throw Error('无法使用 Windows Hello。请先在 Windows 登录选项中设置 PIN 或生物识别，再重试。')
  return result === 'verified'
}
module.exports = { verify, probe: async () => (await run(0n)) === 'supported' }

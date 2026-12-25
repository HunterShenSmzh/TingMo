"""Check Kotlin regex literals with Windows ICU, which catches syntax Java's Pattern accepts."""
import ast
import ctypes as c
import pathlib
import re
import sys

source = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/java"
literal = re.compile(r'\bRegex\(\s*(?:"""(.*?)"""|("(?:\\.|[^"\\])*"))', re.DOTALL)


class ParseError(c.Structure):
    _fields_ = [('line', c.c_int32), ('offset', c.c_int32),
                ('before', c.c_uint16 * 16), ('after', c.c_uint16 * 16)]


def check_pattern(icu, text):
    units = text.encode("utf-16-le")
    err = ParseError()
    status = c.c_int32(0)
    regex = icu.uregex_open(units, len(units) // 2, 0, c.byref(err), c.byref(status))
    if regex:
        icu.uregex_close(regex)
    return (status.value, err.offset) if status.value > 0 or not regex else None


def main():
    if sys.platform != 'win32':
        sys.exit('Run this check on Windows 10/11 with icu.dll.')
    icu = c.WinDLL('icu.dll')
    icu.uregex_open.restype = c.c_void_p
    icu.uregex_open.argtypes = [c.c_char_p, c.c_int32, c.c_uint32, c.POINTER(ParseError), c.POINTER(c.c_int32)]
    icu.uregex_close.restype = None
    icu.uregex_close.argtypes = [c.c_void_p]
    # Negative control: ICU rejects unescaped closing braces in this placeholder pattern.
    if not check_pattern(icu, r'\{\{([a-z_]+)}}'):
        sys.exit('This ICU library does not reproduce the Android placeholder parsing error.')
    total = 0
    failures = 0
    for file in source.rglob('*.kt'):
        code = file.read_text(encoding='utf-8-sig')
        for m in literal.finditer(code):
            total += 1
            pattern = m[1] if m[1] is not None else ast.literal_eval(m[2])
            result = check_pattern(icu, pattern)
            if result:
                failures += 1
                line = code.count('\n', 0, m.start()) + 1
                print(f'{file.name}:{line} ICU error {result[0]} at offset {result[1]}')
    print(f'ICU checked {total} literal patterns, {failures} failed')
    return int(total == 0 or failures > 0)


if __name__ == '__main__':
    sys.exit(main())

#!/bin/sh
# Test the public CLI, including its error exit status and generated source.
set -eu
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
generate() {
    case "$lang" in
        java) java -cp build Generate "$@" ;;
        swift) .build/greenpack-gen "$@" ;;
    esac
}
lang=$1
for name in Gocompat Deleg3 Mapcases; do
    package=$(printf %s "$name" | tr A-Z a-z)
    generate "$name" "test/schemas/$package/types.go" >"$tmp/out"
    cmp "$tmp/out" "test/$name.$lang"
done

cat >"$tmp/wire.go" <<'GO'
package wire
import (
    clock "time"
)
type (
    Item struct {
        Children []Item `zid:"3"`
        Ignored *Item `msg:"-"`
        Name string `msg:"label,omitempty,deprecated" zid:"1"`
        Old struct{} `zid:"2"`
        ID [Length]byte `zid:"0"`
        At clock.Time `zid:"4"`
        Role Kind `zid:"5"`
        Other int `zid:"-1"`
    }
    Plain struct { A, B bool; C []byte }
)
GO
cat >"$tmp/types.go" <<'GO'
package wire
type Kind uint16
const (
    First Kind = (1 << 8) + iota
    Second
    Length = 2 + 3 * 4 /* lengths are constants */
    Max uint64 = 0xffff_ffff_ffff_ffff
    Same uint64 = (1 << 64) - 1
    Half uint64 = ((1 << 70) / 128) + (-12 / 4)
    Mask uint8 = (0xff &^ 0xf0) ^ (1 << 2)
    Count uint16 = (1 << 65) >> 62
    Rem uint8 = (1 << 67) % 5
)
GO
generate Wire "$tmp/wire.go" "$tmp/types.go" >"$tmp/out"
grep -Fq 'Item 6 ID:ID_zid00_ary:#14 Name:label_zid01_str:str Old::skip Children:Children_zid03_slc:[]@Item At:At_zid04_tim:time Role:Role_zid05_rct:u16 Ignored::skip Other::skip' "$tmp/out"
grep -Fq 'Plain -1 A:A__boo:bool B:B__boo:bool C:C__bin:bin' "$tmp/out"
grep -q 'Second.*0x101' "$tmp/out"
grep -q 'Max.*0xffffffffffffffff' "$tmp/out"
grep -q 'Same.*0xffffffffffffffff' "$tmp/out"
grep -q 'Half.*0x7ffffffffffffffd' "$tmp/out"
grep -q 'Mask.*0xb' "$tmp/out"
grep -q 'Count.*0x8' "$tmp/out"
grep -q 'Rem.*0x3' "$tmp/out"
if [ "$lang" = java ]; then
    generate example.Wire "$tmp/wire.go" "$tmp/types.go" >"$tmp/out"
    grep -q '^package example;' "$tmp/out"
fi

reject() {
    printf 'package p\ntype Item struct { %s }\n' "$1" >"$tmp/bad.go"
    if generate Wire "$tmp/bad.go" >"$tmp/out" 2>"$tmp/err"; then
        echo "accepted invalid field $1" >&2
        exit 1
    fi
    test ! -s "$tmp/out"
    grep -q "$2" "$tmp/err" || { cat "$tmp/err" >&2; exit 1; }
}
reject 'Child Item' 'recursive value'
reject 'X int32' 'unsupported'
reject 'X *uint8' 'unsupported'
reject 'X map[bool]uint8' 'unsupported'
reject 'X []uint8' 'unsupported'
reject 'X bool `zid:"1"`' 'start at 0'
reject 'X bool `msg:"a b"`' 'invalid wire key'
reject 'A bool `zid:"0"`; B bool `zid:"0"`' 'duplicate'
reject 'A bool `zid:"0"`; B bool' 'has no zid'
reject 'X [1 / 0]byte' 'Item.X'
reject 'X [(1 << 64) + 1]byte' 'Item.X'
reject 'X [NoSize]byte' 'unresolved constant'
if generate Greenpack "$tmp/types.go" >"$tmp/out" 2>"$tmp/err"; then exit 1; fi

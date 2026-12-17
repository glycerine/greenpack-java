# greenpack-java

[greenpack](https://github.com/glycerine/greenpack) for Java. greenpack is
msgpack2 in which every struct is a map whose keys carry the field name, a
stable field number (zid) and a type clue: `BankID_zid05_ary`. Fields can
be added over time without breaking old readers.

greenpack-java stands alone: it needs no Go to build, generate code or run
its tests. It writes **the same bytes** as Go greenpack v0.545.0, and reads
in two modes:

- **strict**: the security profile. Exactly one encoding of each value is
  accepted, so a message cannot be re-encoded into a different byte string
  with the same meaning. Go has the same
  decoder: `greenpack -strict` generates `UnmarshalMsgStrict`.
- **lenient**: accepts what Go greenpack's decoders accept, with the values
  they produce.


----------
Copyright (C) 2026 Jason E. Aten, Ph.D.

License: MIT (see the LICENSE file).

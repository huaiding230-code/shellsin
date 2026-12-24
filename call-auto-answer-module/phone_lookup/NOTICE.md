Special-number lookup data
==========================

The offline special/business number records are derived from:

- Project: xdtianyu/PhoneNumber
- Source file: phone-number/src/main/res/raw/common.db
- Pinned commit: 11c2edd3c20d6500ad3073c85a6c2ea14e6489fd
- Upstream source database Git blob: 8a416768fe099a1e4a3a9891c157394b23b945cd
- License: Apache License 2.0 (see LICENSE)

The SQLite source is converted at build time into a compact, sorted,
read-only exact-match index. The APK does not include or execute the
upstream query framework or its network lookup providers.

Upstream project: https://github.com/xdtianyu/PhoneNumber

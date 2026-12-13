// Standalone STUN test: queries two STUN servers through stun_detect() and prints the
// result. Build and run:
//   gcc -Wall -Wextra devtools/stun_test.c nxnative/dm/host/stun_client.c -o /tmp/stun_test
//   /tmp/stun_test                          (Google servers, needs real UDP egress)
//   /tmp/stun_test 127.0.0.1 127.0.0.2     (local fake STUN servers on port 19302)
#include <stdio.h>
#include "../nxnative/dm/host/stun_client.h"

int main(int argc, char **argv) {
    struct stun_info info;
    int rc;
    if (argc >= 3) {
        rc = stun_detect_servers(&info, 5000, argv[1], argv[2]);
    } else {
        rc = stun_detect(&info, 5000);
    }
    // stun_detect() already logs the "[lan] stun: nat type ..." line.
    fprintf(stderr, "[lan] stun: min_port %u max_port %u last_update_time %ld rc=%d\n",
            info.min_port, info.max_port, (long)info.last_update_time, rc);
    return rc == 0 ? 0 : 1;
}

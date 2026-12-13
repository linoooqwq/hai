/*
 * lan_lcver_test.c - unit test for the per-member lcVersion plumbing.
 * The alpha10 device run showed the guest at lc_version 0 on the host:
 * JOIN carried no lcVersion and member objects carried none either, so
 * the host never progressed the session and the guest never replied.
 * This pins the client side of the fix: build_join_msg must carry
 * lcVersion, and parse_member_obj must read it (0 when absent).
 * No relay is needed: the test includes lan_relay.c and calls the
 * static helpers directly.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "lan_relay.c"

static int failures = 0;
static void check(int cond, const char *what)
{
    printf("[lan_lcver_test] %s: %s\n", cond ? "ok" : "FAIL", what);
    fflush(stdout);
    if (!cond)
        failures++;
}

int main(void)
{
    /* build_join_msg must carry lcVersion. g_challenge is the challenge
     * the relay issued; a base64 blob decodes to the proof input. */
    snprintf(g_challenge, sizeof(g_challenge), "%s", "AAAAAAAAAAAAAAAAAAAAAA==");
    char msg[2048];
    if (build_join_msg("ABCDEF", "Guest", "testpw123", msg, sizeof(msg), 8318) != 0) {
        fprintf(stderr, "[lan_lcver_test] build_join_msg failed\n");
        return 1;
    }
    check(strstr(msg, "\"type\":\"JOIN\"") != NULL, "join message is a JOIN");
    check(strstr(msg, "\"lcVersion\":8318") != NULL, "join message carries lcVersion 8318");
    /* A negative lc_version clamps to 0 (same rule as CREATE). */
    if (build_join_msg("ABCDEF", "Guest", "testpw123", msg, sizeof(msg), -5) != 0) {
        fprintf(stderr, "[lan_lcver_test] build_join_msg (negative) failed\n");
        return 1;
    }
    check(strstr(msg, "\"lcVersion\":0") != NULL, "negative lc_version clamps to 0");

    /* parse_member_obj must read lcVersion, and leave 0 when absent. */
    lan_member_t m;
    const char *with = "{\"username\":\"Guest\",\"virtualIp\":\"10.114.0.2\",\"isHost\":false,\"online\":true,\"advHex\":\"\",\"lcVersion\":8318}";
    if (parse_member_obj(with, &m) != 0) {
        fprintf(stderr, "[lan_lcver_test] parse_member_obj failed\n");
        return 1;
    }
    check(m.lc_version == 8318, "member lcVersion 8318 parsed");
    check(strcmp(m.username, "Guest") == 0, "member username still parses");
    check(strcmp(m.virtual_ip, "10.114.0.2") == 0, "member virtualIp still parses");
    const char *without = "{\"username\":\"Guest\",\"virtualIp\":\"10.114.0.2\",\"isHost\":false,\"online\":true,\"advHex\":\"\"}";
    if (parse_member_obj(without, &m) != 0) {
        fprintf(stderr, "[lan_lcver_test] parse_member_obj (no lcVersion) failed\n");
        return 1;
    }
    check(m.lc_version == 0, "member without lcVersion reads 0");
    if (failures) {
        fprintf(stderr, "[lan_lcver_test] %d failure(s)\n", failures);
        return 1;
    }
    printf("[lan_lcver_test] all OK\n");
    return 0;
}

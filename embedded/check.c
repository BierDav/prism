// Run each ARM ABI under qemu with the target C library.
#include <assert.h>
#include <stdio.h>
#include <string.h>

extern int prism_start(const char *);
extern int prism_worked(void);
extern int prism_severity(const char *);
extern int prism_percent(double);
extern int prism_reconnect(int, int, int, int);
extern int prism_status(const char *, const char *, const char *, int, int, int, int, char *, int);

int main(int argc, char **argv) {
    assert(argc == 2);
    assert(prism_start(argv[1]) == 0);
    assert(prism_severity("critical") == 0);
    assert(prism_severity("custom") == 1);
    assert(prism_severity("info") == 2);
    assert(prism_percent(0.4237) == 42);
    assert(prism_percent(1.4) == 100);
    assert(prism_reconnect(1, 0, 0, 0) == 1);
    assert(prism_reconnect(1, 0, 1, 0) == 0);
    assert(prism_reconnect(1, 1, 1, 0) == 1);
    assert(prism_reconnect(1, 0, 0, 1) == 0);
    assert(prism_reconnect(0, 1, 0, 0) == 0);
    char text[1024] = {0};
    int n = prism_status(NULL, "tv", "127.0.0.1", 1, 0, 1, 4, text, sizeof(text));
    assert(n > 0 && n < sizeof(text));
    assert(!strcmp(text, "NetBird: connected as tv (127.0.0.1), signal down, 1 peer of 4"));
    assert(prism_worked() == 0);
    puts(text);
    return 0;
}

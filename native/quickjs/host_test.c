#include "diagnostic_core.h"
#include <stdio.h>
int main(void) {
    for (int i = 0; i < 10; ++i) {
        int result = quickjs_diagnostic_check();
        if (result != 31) {
            fprintf(stderr, "check run %d failed: %d/31\n", i+1, result);
            return 1;
        }
    }
    puts("PASS: 10 rounds x 5 native checks = 50/50");
    return 0;
}

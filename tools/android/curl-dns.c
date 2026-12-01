/* Android libcurl: keep curl's threaded resolver, connect/redirect machinery
 * and cancellation. The callback supplies only numeric results from DoH. */
#include <netdb.h>
#include <stdlib.h>
#include <string.h>

static char *(*resolve_doh)(const char *);

__attribute__((visibility("default")))
void nuvio_curl_resolver_v1(char *(*resolve)(const char *)) {
  resolve_doh = resolve; /* Installed once, before curl_global_init. */
}

int nuvio_curl_dns_strict(void) {
  return resolve_doh != NULL;
}

int __real_getaddrinfo(const char *, const char *, const struct addrinfo *, struct addrinfo **);

int __wrap_getaddrinfo(const char *host, const char *service, const struct addrinfo *hints,
                       struct addrinfo **result) {
  struct addrinfo numeric = {0};
  struct addrinfo **tail = result;
  char *addresses, *save = NULL, *ip;
  int error;

  if (!resolve_doh || !host || (hints && (hints->ai_flags & AI_NUMERICHOST)))
    return __real_getaddrinfo(host, service, hints, result);

  if (hints) numeric = *hints;
  numeric.ai_flags = (numeric.ai_flags & ~AI_ADDRCONFIG) | AI_NUMERICHOST;
  error = __real_getaddrinfo(host, service, &numeric, result);
  if (!error) return 0; /* Literals, including scoped IPv6, never go to DoH. */

  *result = NULL;
  addresses = resolve_doh(host);
  if (!addresses) return EAI_AGAIN;
  for (ip = strtok_r(addresses, " ", &save); ip; ip = strtok_r(NULL, " ", &save)) {
    struct addrinfo *entry = NULL;
    error = __real_getaddrinfo(ip, service, &numeric, &entry);
    if (error == EAI_MEMORY) {
      if (*result) freeaddrinfo(*result);
      *result = NULL;
      free(addresses);
      return error;
    }
    if (error || !entry) continue;
    *tail = entry;
    while (*tail) tail = &(*tail)->ai_next;
  }
  free(addresses);
  return *result ? 0 : EAI_NONAME;
}

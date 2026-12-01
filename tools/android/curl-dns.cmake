# Loaded at curl's project() and applied after its lib/ targets exist.
function(nuvio_curl_dns)
  set(adapter "${NUVIO_CURL_DNS_DIR}/curl-dns.c")
  target_sources(libcurl_shared PRIVATE "${adapter}")
  target_link_options(libcurl_shared PRIVATE "LINKER:--wrap=getaddrinfo")

  # Preserve curl's redirect semantics. Strip arbitrary custom headers on a
  # cross-origin hop in strict mode, including unknown addon token headers.
  # Generate this file in the build tree, leaving the downloaded source intact.
  set(source "${CMAKE_CURRENT_SOURCE_DIR}/lib/http.c")
  file(READ "${source}" http)
  set(anchor "      else if((curlx_str_casecompare(&name, \"Authorization\") ||")
  string(FIND "${http}" "${anchor}" match)
  if(match LESS 0)
    message(FATAL_ERROR "curl: revise o filtro de cabeçalhos DNS Cloudflare")
  endif()
  set(filter [=[
      else if(nuvio_curl_dns_strict() && !Curl_auth_allowed_to_host(data) &&
              !(curlx_str_casecompare(&name, "Accept") ||
                curlx_str_casecompare(&name, "Accept-Encoding") ||
                curlx_str_casecompare(&name, "Accept-Language") ||
                curlx_str_casecompare(&name, "Range") ||
                curlx_str_casecompare(&name, "User-Agent")))
        ;
]=])
  string(PREPEND http "int nuvio_curl_dns_strict(void);\n")
  string(REPLACE "${anchor}" "${filter}${anchor}" http "${http}")
  set(patched "${CMAKE_CURRENT_BINARY_DIR}/nuvio-curl-http.c")
  file(WRITE "${patched}" "${http}")
  get_target_property(sources libcurl_shared SOURCES)
  if(NOT "http.c" IN_LIST sources)
    message(FATAL_ERROR "curl: não foi possível integrar o filtro de cabeçalhos")
  endif()
  list(REMOVE_ITEM sources "http.c")
  list(APPEND sources "${patched}")
  set_property(TARGET libcurl_shared PROPERTY SOURCES "${sources}")
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${source}")
  target_include_directories(libcurl_shared PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/lib")
endfunction()

cmake_language(DEFER CALL nuvio_curl_dns)

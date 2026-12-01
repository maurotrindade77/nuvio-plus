# DNS Cloudflare integrado no Android

A opção fica em **Ajustes → Reprodução → Rede**. A instalação nova começa com o DNS Cloudflare ligado. A escolha fica no aparelho e entra em vigor ao encerrar e abrir o aplicativo em um novo processo. Depois, abra a reprodução novamente. A linha mostra o modo em uso e avisa quando a mudança aguarda a reinicialização.

**Testar DNS Cloudflare** abre um painel e consulta os registros A e AAAA de `example.com` pelo resolvedor DoH do Nuvio. O resultado informa se as duas consultas retornaram endereços, se o resultado foi parcial ou se não houve resposta válida. Uma resposta válida sem endereço aparece com esse estado e com o IP do servidor que a enviou. O painel também mostra o número e a duração da tentativa e permite testar novamente. Uma troca de rede invalida o resultado anterior. Para conferir a reprodução, abra um vídeo.

## Arquitetura e alcance

- O APK usa DoH binário em `https://cloudflare-dns.com/dns-query`. O endereço preferencial de conexão é `1.1.1.1`, seguido por `1.0.0.1`, `2606:4700:4700::1111` e `2606:4700:4700::1001`. Cada rota liga TLS a um IP conhecido, com hostname, SNI e validação de cadeia da plataforma para `cloudflare-dns.com`. A e AAAA são consultas separadas. Em uma rede somente IPv6, é necessário alcançar pelo menos um IP IPv6 do resolvedor. Conectar a serviços de conteúdo que só têm A também depende de conectividade IPv4 ou CLAT no aparelho.
- A receita Android fixa libcurl 8.22.0 com mbedTLS 3.6.7, resolvedor por threads e bundle Mozilla configurado pelo núcleo para os caminhos de TLS estrito. O curl oferece `CURLOPT_DOH_URL` com bootstrap por `CURLOPT_RESOLVE`. Nesta implementação, a função de resolução da libcurl recebe resultados numéricos do resolvedor do APK via JNI. Isso compartilha a política de cache e failover inclusive em redirecionamentos e evita refazer transferências inteiras para alternar o servidor DoH. Os handles continuam usando o fluxo de execução, Range, streaming, cancelamento e TLS de conteúdo existente. O símbolo `nuvio_curl_resolver_v1` identifica a biblioteca compatível.
- Media3 1.8.0 usa `OkHttpDataSource` na fábrica principal, na revalidação de playlists ao vivo e na fábrica de licenças DRM, caso um item forneça configuração DRM. A fábrica principal cobre progressivo, HLS, DASH, chaves, segmentos e legendas HTTP. A seleção de fontes, debrid, download de legendas no núcleo, sondagens, aquecimento, Range e proxies de reprodução do núcleo passam pela libcurl. O downloader paralelo mantém seus workers e usa o mesmo resolvedor em cada conexão. As chamadas Java de reserva via JNI também usam esse resolvedor.
- No modo estrito, os clientes próprios conectam diretamente. Redirecionamentos entre origens descartam cabeçalhos privados e preservam Range e os cabeçalhos públicos de negociação. Na rota OkHttp, redirecionamentos que levariam um corpo a outra origem são recusados. O modo desligado restaura os clientes e o DNS anteriores após reiniciar. IPs literais, loopback, arquivos locais e fontes não HTTP continuam com os carregadores apropriados.
- O motor P2P embutido tem resolvedor e trackers próprios e fica indisponível no modo estrito. O cliente HTTP para um servidor P2P externo continua coberto até o servidor. O servidor, os players externos e o Android administram o próprio DNS. Nomes de LAN resolvidos apenas pelo DNS local podem exigir IP literal ou o modo desligado.

## Failover, cache e troca de rede

Cada tentativa tem até 1 segundo, com até quatro rotas por família e prazo de até 8 segundos para o par. Erro de conexão, timeout, HTTP inválido ou erro DNS recuperável como SERVFAIL permite tentar outra rota. NXDOMAIN encerra a busca com resultado negativo. Uma resposta válida sem registros encerra a busca daquela família. O resolvedor pode entregar a família disponível quando a outra falha. Quando nenhuma resposta útil está disponível, o app recebe uma falha de DNS sem recorrer ao DNS do sistema.

O cache em memória guarda até 256 nomes, compartilha consultas simultâneas para o mesmo nome e respeita o menor TTL das respostas úteis e da cadeia CNAME, limitado a 300 s. Respostas negativas podem ser guardadas até 60 s com o menor TTL entre o SOA e seu campo MINIMUM. Uma falha de uma família limita a reutilização do resultado parcial a 5 s. Falhas são suprimidas por 5 s para o mesmo nome. Rotas com falha HTTP ou de transporte ficam em espera por 15 s. Esses intervalos de falha não são TTLs DNS. Uma mudança observada na rede descarta o cache e os clientes Java anteriores, cancela suas chamadas de conteúdo e impede a reutilização posterior dos handles nativos antigos.

## Compilação

Use o SDK Android 35, NDK 27.2.12479018, CMake 3.22.1, Build-Tools 35.0.0 e o Build-Tools 34.0.0 selecionado pelo AGP 8.7.3. Use JDK 17 ou um JDK compatível com Gradle 8.9. O script já existente espera `ANDROID_HOME` e `JAVA_HOME` no Linux. Para o modo padrão com parser MKV em Rust, instale também os alvos `aarch64-linux-android` e `armv7-linux-androideabi` e use a configuração de Cargo descrita em `tools/rust-mkvcore.sh`.

```bash
bash tools/android/deps.sh
bash tools/android.sh --debug-only
NUVIO_APK_LITE=1 bash tools/android.sh --debug-only
```

Para testar login e fontes autenticadas, use a configuração de serviço do fork em `local.properties` ou aponte `NUVIO_PROPERTIES` para um arquivo local protegido. `NUVIO_REQUIRE_CORE=1` exige essa configuração nos comandos de empacotamento. Os APKs de verificação podem ser compilados sem essa configuração para testar a integração e a instalação.

O workflow Debug do GitHub gera essas propriedades a partir da versão oficial Lite ARM64 2.0.8, verificada por SHA-256. Ele verifica cada ABI empacotada antes de publicar os APKs. O arquivo temporário contém a chave pública `anon` de cliente e as URLs do serviço e do QR.

O primeiro comando recompila a libcurl das duas ABIs com o adaptador DoH. A build Debug usa o sufixo existente `.strictdebug` e escreve o APK universal ou os dois APKs Lite em `build/android/`. A build de produção usa o procedimento e a chave de assinatura existentes. Para diagnóstico da build com o parser C, use `NUVIO_RUST_MKVCORE=0` no comando de empacotamento.

Para os testes JVM, depois de preparar as fontes SDL e o estágio pelo script de compilação:

```bash
android/gradlew -p android \
  -Pnuvio.sdlSrc="${NUVIO_ANDROID_CACHE:-$HOME/.cache/nuvio-android}/src" \
  -Pnuvio.estagio="$PWD/build/android" \
  -Pnuvio.ffmpegAar="$PWD/build/android/media3-ffmpeg-16kb.aar" \
  :app:testDebugUnitTest
```

`tests/android_doh_curl.py` também aceita o caminho para uma libcurl Linux compilada da mesma versão com `-DCMAKE_PROJECT_CURL_INCLUDE="$PWD/tools/android/curl-dns.cmake"`, `-DNUVIO_CURL_DNS_DIR="$PWD/tools/android"`, `-DENABLE_ARES=OFF` e `-DENABLE_THREADED_RESOLVER=ON`.

## Validação no aparelho

1. Instale o APK Debug em um celular ou tablet e em uma TV Android ou Google TV. Confirme controle remoto e toque nos Ajustes. Alterne a opção, use `adb shell am force-stop space.nuvio.nativelegacy.strictdebug`, reabra o app e verifique a preferência e o teste de A/AAAA. Use nomes de fixture exclusivos em cada rodada e uma sessão nova para evitar DNS e mídia em cache.
2. Em uma rede de teste com DNS convencional indisponível e rotas Cloudflare liberadas, abra um addon controlado e reproduza uma fonte em um hostname público exclusivo. Verifique os pedidos no servidor do addon e da mídia. Capture no roteador ou em um emulador controlado com registro de UID/processo e correlacione com o hostname e o horário do teste. O Android e outros processos podem fazer DNS próprio.
3. Repita com recusa imediata, descarte de pacotes (timeout) e falha HTTPS no primário. Confirme pelo tráfego que o alternativo recebe o pedido e a mídia abre. A simulação de HTTP 503 deve usar um fixture TLS confiável em uma build de teste, sem interceptar ou enfraquecer o TLS do APK distribuído. Bloqueie então os quatro IPs, deixe o DNS do sistema disponível e confirme erro sem pedido ao servidor da fixture. Compare com o modo desligado. Teste separadamente NXDOMAIN, resposta sem A e SERVFAIL em nomes de uma zona controlada.
4. Teste um redirecionamento entre dois nomes da fixture. Confirme nos servidores que Range chegou ao segundo e tokens e cookies ficaram no primeiro. Sirva MP4/MKV com HTTP 206, faça seek e verifique a retomada. Repita com downloads paralelos e uma fonte que recusa Range. Desconecte durante uma transferência e confirme recuperação ou erro através do mesmo resolvedor.
5. Use HLS ao vivo com atualização de playlist e variantes em hosts distintos. Teste DASH, chaves HLS e legendas externas. Se disponível, use mídia DRM configurada e uma licença de teste. Troque de Wi-Fi ou Ethernet durante a reprodução, verifique a reconexão e repita com IPv6 somente. Confirme aceleração de hardware, áudio e passthrough compatíveis, HDR/Dolby Vision, legendas e retomada em hardware real.

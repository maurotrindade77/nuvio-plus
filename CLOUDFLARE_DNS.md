# DNS Cloudflare no Android

Em **Ajustes → Rede**, o controle **DNS Cloudflare** fica desligado em uma instalação nova. A escolha é salva no aparelho e é lida uma vez ao iniciar o processo. Se a linha indicar uma alteração pendente, force a parada do NuvioTV nas configurações do Android e abra o app novamente.

**Testar DNS Cloudflare** consulta A e AAAA de `example.com` pelos mesmos clientes DoH usados pelo app. Cada tentativa ignora o cache DNS e o intervalo de espera das rotas de tentativas anteriores. O painel exibe o resultado de cada consulta, o IP do servidor que respondeu, o número da tentativa e o tempo total. Para verificar a reprodução, abra um vídeo.

## Alcance

- O resolvedor usa DNS sobre HTTPS binário em `https://cloudflare-dns.com/dns-query`. A ordem de conexão é `1.1.1.1`, `1.0.0.1`, `2606:4700:4700::1111` e `2606:4700:4700::1001`. O cliente dedicado conecta a um IP conhecido, com SNI, verificação de hostname e validação da cadeia TLS do Android para `cloudflare-dns.com`.
- No modo Cloudflare, os clientes integrados conectam diretamente para que o próprio app resolva o destino. Esse modo não recorre ao DNS padrão quando o DoH falha. IPs literais e nomes `localhost` continuam funcionando sem uma consulta Cloudflare. Nomes que só existem no DNS da rede local podem exigir um IP literal ou o modo padrão.
- Os clientes OkHttp de add-ons, o backend HTTP/WebSocket do Supabase, a carga de imagens e os clientes HTTP do app que já priorizavam IPv4 usam o resolvedor selecionado. Essa ordenação também vale no modo Cloudflare.
- A reprodução Media3 herda a seleção nos clientes HTTP, incluindo a alternativa de TLS para mídias locais, a tentativa HTTP/2, o caminho paralelo de Range, as leituras de capítulos MKV, playlists e segmentos HLS e DASH, chaves HLS, sondagens e legendas HTTP internas. O modo selecionado também cobre downloads e sondagens de legendas usados pela sincronização. A política de certificados dos servidores de mídia e add-ons permanece a do respectivo cliente, enquanto as consultas DoH sempre usam validação TLS.
- MPV, players externos e protocolos ou serviços que resolvem nomes em componentes próprios seguem o DNS desses componentes. Isso inclui o processo nativo do Usenet, conexões abertas por extensões fora dos clientes do app, o navegador de login e o download do modelo ASR. Quando o Media3 informa uma falha do resolvedor Cloudflare, o app não tenta contorná-la trocando automaticamente para MPV.
- O Android mantém suas próprias configurações de DNS. Uma troca da rede padrão ou de suas propriedades de link invalida o cache DoH e o diagnóstico, cancela as chamadas DoH antigas e força novas consultas nas próximas resoluções. Conexões de conteúdo já estabelecidas continuam sob controle de seus clientes.

## Prazos e cache

Cada rota tem até 1 segundo, com até 4 segundos para A e 8 segundos no conjunto A/AAAA. Respostas válidas sem endereço encerram a consulta daquela família. NXDOMAIN, respostas vazias e SERVFAIL têm o tratamento da implementação de referência. O cache em memória guarda até 256 nomes e compartilha consultas concorrentes. TTL positivo e CNAME são limitados a 300 s, negativo com SOA a 60 s, e falhas ou resultados com uma família indisponível a 5 s. Falhas HTTP ou de transporte deixam a rota em espera por 15 s.

## Validação

Os testes JVM injetam respostas DNS binárias e falhas de transporte. Eles cobrem as rotas, validação, TTL, endereço literal, DNS padrão, teste repetido, estados do diagnóstico e invalidação por troca de rede.

```sh
./gradlew :app:testFullDebugUnitTest --tests '*CloudflareDns*' --tests '*SettingsCatalogTest*'
./gradlew :app:testPlaystoreDebugUnitTest --tests '*CloudflareDns*' --tests '*SettingsCatalogTest*'
```

Em um aparelho, valide o fluxo nas duas condições de DNS após reiniciar o processo. Use um add-on e uma fonte autorizada e, quando possível, gravações de uma rede de teste para conferir pedidos a hostnames inéditos. Verifique autenticação, playlist HLS ou DASH, segmentos, legendas externas e troca entre duas redes enquanto o diagnóstico está aberto. Em Android TV e Google TV, teste navegação por D-pad, ativação, reexecução e retorno de foco. Nas variantes com interface por toque, repita essas ações por toque. Reprodução por hardware, áudio e retomada exigem o aparelho correspondente.

## Atribuição

O resolvedor e o diagnóstico foram adaptados do **Nuvio Native Legacy**, de **Mauro Trindade**, sob GPL-3.0. A referência é a revisão [8425838a2 e seus arquivos de DNS](https://github.com/maurotrindade77/nuvio-plus/tree/8425838a2331fac9e5008087f24946d2f23cd23e/docs/features/dns-cloudflare). A decodificação DNS usa dnsjava 3.6.3 sob licença BSD de três cláusulas.

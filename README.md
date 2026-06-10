# Minecraft Dev Server Helper

Plugin para IntelliJ IDEA 2025 pensado para acelerar o desenvolvimento de plugins Minecraft.

## Desenvolvimento

Por padrao, o build usa a versao definida em `intellijPlatformVersion` no `gradle.properties`.
Isso deixa o projeto portavel para outros computadores e para CI/Marketplace.

Para evitar download da IDE durante desenvolvimento local, passe um caminho instalado:

```powershell
.\gradlew.bat buildPlugin -PlocalIdePath="C:/Program Files/JetBrains/IntelliJ IDEA 2025.3.1.1"
```

O plugin instalado pelo Marketplace nao depende desse caminho local; isso vale apenas para compilar/testar o projeto.

## MVP atual

- Tool Window `Minecraft Dev Server` dentro da IDE.
- Selecao de um `spigot.jar` ou `paper.jar` local.
- Preparacao automatica de um servidor local em `.ed-minecraft-dev/server`.
- `eula.txt` e `server.properties` gerenciados para um ambiente pequeno e rapido.
- Start, stop e restart do servidor pela IDE.
- Console integrado para enviar comandos padrao do servidor.
- Restart automatico com debounce quando um novo JAR compilado aparece em `build/libs` ou `target`.
- Copia automatica do JAR mais recente em `build/libs` ou `target` para a pasta `plugins`.
- Botao `Run Client` que tenta executar `gradlew runClient` em projetos Gradle com client de desenvolvimento.
- Fallback do `Run Client` inicia diretamente uma versao instalada do Minecraft Java em `%APPDATA%\.minecraft`, sem abrir o Launcher.

## Como gerar o plugin

```powershell
.\gradlew.bat buildPlugin
```

O ZIP instalavel fica em `build/distributions`.

Para instalar na IDE principal, use `Settings > Plugins > Install Plugin from Disk...` e selecione o ZIP gerado.

O painel fica em `View > Tool Windows > Minecraft Dev Server` depois de reiniciar a IDE.

## Observacoes importantes

O Minecraft/Spigot sempre precisa carregar pelo menos um mundo. O MVP reduz custo usando um mundo flat pequeno, `view-distance` e `simulation-distance` baixos, e opcao para limpar o mundo a cada start.

A conexao automatica do Minecraft Java ao servidor depende do tipo de projeto. O botao `Run Client` tenta usar `gradlew runClient` quando essa task existe.

Em projetos Maven de plugin Spigot/Paper, normalmente nao existe uma task equivalente a `runClient`.
Nesses casos, o plugin lista as versoes instaladas em `%APPDATA%\.minecraft\versions`, inicia a versao selecionada com usuario offline `Dev` e conecta em `localhost:<porta>`.
Se uma versao ainda nao estiver baixada, instale/rode essa versao uma vez pelo Launcher oficial para baixar assets e libraries.

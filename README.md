# ED Minecraft Plugins

Plugin para IntelliJ IDEA 2025 pensado para acelerar o desenvolvimento de plugins Minecraft.

Por padrao, o build usa a IntelliJ instalada localmente em:

```text
C:/Program Files/JetBrains/IntelliJ IDEA 2025.3.1.1
```

Se a IDE estiver em outro lugar, altere `localIdePath` em `gradle.properties`.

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
- Fallback do `Run Client` inicia diretamente o Minecraft Java `1.8.9` instalado em `%APPDATA%\.minecraft`, sem abrir o Launcher.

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
Nesses casos, o plugin tenta iniciar diretamente o Minecraft Java `1.8.9` ja instalado em `%APPDATA%\.minecraft`, usando usuario offline `Dev` e conectando em `localhost:<porta>`.
Se a versao `1.8.9` ainda nao estiver baixada, instale/rode essa versao uma vez pelo Launcher oficial para baixar assets e libraries.

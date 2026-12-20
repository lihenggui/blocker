# `:feature:search:impl`

## Module dependency graph

<!--region graph-->
```mermaid
---
config:
  layout: elk
  elk:
    nodePlacementStrategy: SIMPLE
---
graph TB
  subgraph :feature
    direction TB
    subgraph :feature:search
      direction TB
      :feature:search:api[api]:::android-library
      :feature:search:impl[impl]:::android-library
    end
    subgraph :feature:appdetail
      direction TB
      :feature:appdetail:api[api]:::android-library
    end
    subgraph :feature:ruledetail
      direction TB
      :feature:ruledetail:api[api]:::android-library
    end
  end
  subgraph :core
    direction TB
    :core:common[common]:::android-library
    :core:component-controller[component-controller]:::android-library
    :core:data[data]:::android-library
    :core:database[database]:::android-library
    :core:datastore[datastore]:::android-library
    :core:datastore-proto[datastore-proto]:::jvm-library
    :core:designsystem[designsystem]:::android-library
    :core:domain[domain]:::android-library
    :core:ifw-api[ifw-api]:::android-library
    :core:model[model]:::android-library
    :core:navigation[navigation]:::android-library
    :core:network[network]:::android-library
    :core:sdk-hook-contract[sdk-hook-contract]:::jvm-library
    :core:system[system]:::android-library
    :core:ui[ui]:::android-library
    :core:wake[wake]:::android-library
  end

  :core:common -.-> :core:model
  :core:component-controller -.-> :core:common
  :core:component-controller -.-> :core:datastore
  :core:component-controller -.-> :core:ifw-api
  :core:component-controller -.-> :core:model
  :core:component-controller -.-> :core:system
  :core:component-controller -.-> :core:wake
  :core:data --> :core:common
  :core:data -.-> :core:component-controller
  :core:data -.-> :core:database
  :core:data -.-> :core:datastore
  :core:data -.-> :core:ifw-api
  :core:data --> :core:model
  :core:data -.-> :core:network
  :core:data -.-> :core:sdk-hook-contract
  :core:data -.-> :core:system
  :core:data -.-> :core:wake
  :core:database --> :core:model
  :core:datastore -.-> :core:common
  :core:datastore --> :core:datastore-proto
  :core:datastore --> :core:model
  :core:domain -.-> :core:common
  :core:domain -.-> :core:component-controller
  :core:domain -.-> :core:data
  :core:domain -.-> :core:ifw-api
  :core:domain --> :core:model
  :core:domain -.-> :core:wake
  :core:ifw-api -.-> :core:common
  :core:ifw-api -.-> :core:model
  :core:network --> :core:common
  :core:system -.-> :core:common
  :core:system --> :core:model
  :core:ui --> :core:designsystem
  :core:ui --> :core:model
  :core:ui -.-> :core:sdk-hook-contract
  :core:wake -.-> :core:ifw-api
  :core:wake -.-> :core:model
  :feature:appdetail:api --> :core:navigation
  :feature:ruledetail:api --> :core:navigation
  :feature:search:api -.-> :core:component-controller
  :feature:search:api -.-> :core:data
  :feature:search:api -.-> :core:domain
  :feature:search:api --> :core:navigation
  :feature:search:impl -.-> :core:component-controller
  :feature:search:impl -.-> :core:data
  :feature:search:impl -.-> :core:designsystem
  :feature:search:impl -.-> :core:domain
  :feature:search:impl -.-> :core:ui
  :feature:search:impl -.-> :feature:appdetail:api
  :feature:search:impl -.-> :feature:ruledetail:api
  :feature:search:impl -.-> :feature:search:api

classDef android-application fill:#CAFFBF,stroke:#000,stroke-width:2px,color:#000;
classDef android-feature fill:#FFD6A5,stroke:#000,stroke-width:2px,color:#000;
classDef android-library fill:#9BF6FF,stroke:#000,stroke-width:2px,color:#000;
classDef android-test fill:#A0C4FF,stroke:#000,stroke-width:2px,color:#000;
classDef jvm-library fill:#BDB2FF,stroke:#000,stroke-width:2px,color:#000;
classDef unknown fill:#FFADAD,stroke:#000,stroke-width:2px,color:#000;
```

<details><summary>Graph legend</summary>

```mermaid
graph TB
  application[application]:::android-application
  feature[feature]:::android-feature
  library[library]:::android-library
  jvm[jvm]:::jvm-library

  application -.-> feature
  library --> jvm

classDef android-application fill:#CAFFBF,stroke:#000,stroke-width:2px,color:#000;
classDef android-feature fill:#FFD6A5,stroke:#000,stroke-width:2px,color:#000;
classDef android-library fill:#9BF6FF,stroke:#000,stroke-width:2px,color:#000;
classDef android-test fill:#A0C4FF,stroke:#000,stroke-width:2px,color:#000;
classDef jvm-library fill:#BDB2FF,stroke:#000,stroke-width:2px,color:#000;
classDef unknown fill:#FFADAD,stroke:#000,stroke-width:2px,color:#000;
```

</details>
<!--endregion-->

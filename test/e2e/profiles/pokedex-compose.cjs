module.exports = {
  name: 'pokedex-compose',
  minutes: { sync: 10, ready: 10 },

  clean: [
    'feature/home/src/main/kotlin/com/skydoves/pokedex/compose/feature/home/HomeViewModel.kt',
    'core/data/src/main/kotlin/com/skydoves/pokedex/compose/core/data/repository/details/DetailsRepositoryImpl.kt',
    'core/model/src/main/kotlin/com/skydoves/pokedex/compose/core/model/Pokemon.kt',
    'feature/home/src/main/kotlin/com/skydoves/pokedex/compose/feature/home/PokedexHome.kt',
    'core/network/src/main/kotlin/com/skydoves/pokedex/compose/core/network/di/NetworkModule.kt',
    'core/datastore/src/main/kotlin/com/skydoves/pokedex/compose/core/datastore/UserPreferencesSerializer.kt',
  ],

  completions: [
    {
      name: 'member across modules',
      file: 'core/data/src/main/kotlin/com/skydoves/pokedex/compose/core/data/repository/details/DetailsRepositoryImpl.kt',
      find: 'pokemonInfoDao.getPokemonInfo',
      offset: 'pokemonInfoDao.'.length,
      expect: ['getPokemonInfo', 'insertPokemonInfo'],
    },
  ],
  definitions: [
    { name: 'class in another module', file: 'feature/home/src/main/kotlin/com/skydoves/pokedex/compose/feature/home/HomeViewModel.kt', find: ': HomeRepository,', offset: 4, expectFile: 'HomeRepository.kt' },
  ],
  hovers: [],
  references: [
    { name: 'Pokemon', file: 'core/model/src/main/kotlin/com/skydoves/pokedex/compose/core/model/Pokemon.kt', find: 'data class Pokemon(', offset: 'data class '.length, min: 11, module: 'feature/home' },
  ],
  codeLens: [{ name: 'Pokemon.kt', file: 'core/model/src/main/kotlin/com/skydoves/pokedex/compose/core/model/Pokemon.kt', resolve: 100 }],

  formatting: 'core/model/src/main/kotlin/com/skydoves/pokedex/compose/core/model/Pokemon.kt',
};

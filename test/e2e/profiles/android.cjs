module.exports = {
  name: 'android',
  minutes: { sync: 10, ready: 10 },

  clean: [
    { file: 'app/src/main/java/com/example/myapplication/MainActivity.kt', budgetMs: 15000 },
  ],

  documentSymbols: [
    {
      name: 'MainActivity outline',
      file: 'app/src/main/java/com/example/myapplication/MainActivity.kt',
      expect: ['MainActivity'],
      budgetMs: 500,
    },
  ],

  workspaceSymbols: [
    {
      name: 'workspace MainActivity',
      query: 'MainActivity',
      expect: ['MainActivity'],
      budgetMs: 500,
    },
  ],

  completions: [
    {
      name: 'member on Bundle',
      file: 'app/src/main/java/com/example/myapplication/MainActivity.kt',
      find: 'super.onCreate(savedInstanceState)',
      offset: 'super.onCreate(savedInstanceState)'.length,
      insert: '\n        savedInstanceState?.',
      type: 'getSt',
      expect: ['getString'],
      budgetMs: 5000,
    },
  ],

  definitions: [
    {
      name: 'ComponentActivity in library',
      file: 'app/src/main/java/com/example/myapplication/MainActivity.kt',
      find: ': ComponentActivity()',
      offset: 4,
      expectFile: 'ComponentActivity',
      budgetMs: 5000,
    },
  ],

  hovers: [
    {
      name: 'Text composable hover',
      file: 'app/src/main/java/com/example/myapplication/MainActivity.kt',
      find: 'Text("Hello World")',
      offset: 1,
      expect: 'Text',
      budgetMs: 5000,
    },
  ],

  references: [
    {
      name: 'onCreate declaration',
      file: 'app/src/main/java/com/example/myapplication/MainActivity.kt',
      find: 'override fun onCreate(',
      offset: 'override fun '.length,
      min: 0,
      budgetMs: 10000,
    },
  ],

  codeLens: [],

  formatting: 'app/src/main/java/com/example/myapplication/MainActivity.kt',
};

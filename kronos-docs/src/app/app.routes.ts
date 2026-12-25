/* eslint-disable es-x/no-arrow-functions, es-x/no-dynamic-import -- Angular 22 targets ES2022. */
import {Routes} from '@angular/router';

export const routes: Routes = [
  {
    path: '',
    children: [
      {
        path: '',
        pathMatch: 'full',
        redirectTo: 'home',
      },
      {
        path: '404',
        loadComponent: () => import('./routes/exception/404.component').then((m) => m.Exception404Component)
      },
      {
        path: 'home',
        loadComponent: () => import('./routes/home/home.component').then(m => m.HomeComponent)
      },
      {
        path: 'blog',
        loadComponent: () => import('./routes/blog/blog.component').then(m => m.BlogComponent)
      },
      {
        path: 'documentation',
        loadChildren: () => import('./documentation.routes').then(m => m.documentationRoutes)
      },
    ],
  },
  {path: '**', redirectTo: '404'},
];

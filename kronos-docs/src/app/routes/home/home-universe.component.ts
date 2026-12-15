// Angular 21 and this WebGL-only UI require modern browser syntax.
/* eslint-disable @lwc/lwc/no-restricted-browser-globals-during-ssr, es-x/no-classes, es-x/no-class-fields, es-x/no-arrow-functions, es-x/no-optional-chaining, es-x/no-optional-catch-binding, compat/compat */
import {ChangeDetectionStrategy, Component, OnDestroy, computed, effect, input, signal} from '@angular/core';
import type {NgtState} from 'angular-three';
import {NgtCanvas, NgtCanvasContent} from 'angular-three/dom';
import {PerspectiveCamera} from 'three';
import {createUniverseScene, UniverseScene} from './home-universe-scene';

interface Chapter {index: string; label: string; zh: string; en: string; zhDetail: string; enDetail: string; code: string}

const CHAPTERS: Chapter[] = [
    {index: '01', label: 'MODEL', zh: '写 Kotlin', en: 'Write Kotlin',
        zhDetail: 'KPojo 就是你的数据模型。字段、主键和关系直接写在类型里。', enDetail: 'Your KPojo is the data model. Fields, keys and relations live in the type.',
        code: 'data class User(...) : KPojo'},
    {index: '02', label: 'COMPILE', zh: '编译期理解模型', en: 'Understand it at compile time',
        zhDetail: '插件生成字段与数据库列的映射，运行时无需反射扫描。', enDetail: 'The plugin generates field-to-column metadata without runtime reflection.',
        code: 'id: Long?  →  BIGINT PRIMARY KEY'},
    {index: '03', label: 'QUERY', zh: '用类型安全的 DSL 查询', en: 'Query with a typed DSL',
        zhDetail: 'Kotlin 表达式被转换成 SQL，选择和条件仍有类型约束。', enDetail: 'Kotlin expressions become SQL while selections and conditions remain typed.',
        code: 'User().select { it.id }.where { ... }'},
    {index: '04', label: 'RESULT', zh: '得到明确的结果形状', en: 'Get a known result shape',
        zhDetail: '从模型到查询结果，类型信息贯穿整个过程。', enDetail: 'Type information follows the path from model to query result.',
        code: 'List<{ id: Long?, username: String }>'}
];

function supportsWebGl(): boolean {
    if (typeof document === 'undefined') return false;
    try {
        const context = document.createElement('canvas').getContext('webgl2');
        context?.getExtension('WEBGL_lose_context')?.loseContext();
        return !!context;
    } catch {
        return false;
    }
}

@Component({
    selector: 'app-home-universe',
    standalone: true,
    imports: [NgtCanvas, NgtCanvasContent],
    templateUrl: './home-universe.component.html',
    styleUrl: './home-universe.component.css',
    changeDetection: ChangeDetectionStrategy.OnPush
})
export class HomeUniverseComponent implements OnDestroy {
    public readonly isZh = input(false);
    public readonly scrollProgress = input(0);
    protected readonly chapters = CHAPTERS;
    protected readonly activeIndex = computed(() => Math.min(3, Math.round(this.scrollProgress() * 3)));
    protected readonly pointer = signal({x: 0, y: 0});
    protected readonly sceneReady = signal(false);
    protected readonly canRender = supportsWebGl();
    protected readonly motion = typeof window === 'undefined'
        || !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    protected readonly camera = {position: [0, 0, 11.5] as [number, number, number], fov: 35};
    protected readonly rendererOptions = {alpha: true, antialias: true};
    protected readonly dpr: [number, number] = [1, 1.5];
    private scene?: UniverseScene;
    private state?: NgtState;
    private animationFrame = 0;

    public constructor() {
        effect(() => {
            const progress = this.scrollProgress();
            if (!this.motion && this.scene) {
                this.scene.update(progress, {x: 0, y: 0}, 0, false);
                this.state?.invalidate();
            }
        });
    }

    private readonly adjustCamera = (): void => {
        const camera = this.state?.camera;
        if (!(camera instanceof PerspectiveCamera)) return;
        camera.position.z = window.matchMedia('(max-width: 760px)').matches ? 10.4 : 11.5;
        camera.updateProjectionMatrix();
        this.state?.invalidate();
    };

    protected canvasCreated(state: NgtState): void {
        this.scene?.dispose();
        this.state = state;
        const camera = state.camera;
        if (!(camera instanceof PerspectiveCamera)) return;
        this.adjustCamera();
        this.scene = createUniverseScene(state.scene, camera);
        window.addEventListener('resize', this.adjustCamera);
        state.invalidate();
        cancelAnimationFrame(this.animationFrame);
        this.animationFrame = requestAnimationFrame(this.animate);
    }

    private readonly animate = (time: number): void => {
        if (!this.scene || !this.state) return;
        this.scene.update(this.scrollProgress(), this.pointer(), time, this.motion);
        if (!this.sceneReady()) this.sceneReady.set(true);
        if (this.motion) this.animationFrame = requestAnimationFrame(this.animate);
        else this.state.invalidate();
    };

    protected movePointer(event: PointerEvent): void {
        if (!this.motion) return;
        const bounds = (event.currentTarget as HTMLElement).getBoundingClientRect();
        this.pointer.set({
            x: Math.max(-1, Math.min(1, (event.clientX - bounds.left) / bounds.width * 2 - 1)),
            y: Math.max(-1, Math.min(1, (event.clientY - bounds.top) / bounds.height * 2 - 1))
        });
    }

    protected resetPointer(): void {
        this.pointer.set({x: 0, y: 0});
    }

    public ngOnDestroy(): void {
        cancelAnimationFrame(this.animationFrame);
        if (typeof window !== 'undefined') window.removeEventListener('resize', this.adjustCamera);
        this.scene?.dispose();
    }
}

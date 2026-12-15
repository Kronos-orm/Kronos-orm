// This Angular 21 canvas scene runs only in browsers with WebGL support.
/* eslint-disable @lwc/lwc/no-restricted-browser-globals-during-ssr, lodash/prefer-lodash-method, es-x/no-arrow-functions, es-x/no-array-prototype-foreach, es-x/no-array-prototype-filter, es-x/no-array-prototype-map, es-x/no-array-isarray, es-x/no-string-prototype-startswith, es-x/no-spread-elements, es-x/no-nullish-coalescing-operators, es-x/no-optional-chaining */
import {
    BufferGeometry, CanvasTexture, DoubleSide, Float32BufferAttribute, Group, LineSegments,
    LineBasicMaterial, Mesh, MeshBasicMaterial, PerspectiveCamera, PlaneGeometry, Points,
    PointsMaterial, Scene
} from 'three';

const LIME = '#dfff67';
const MINT = '#5dfdc2';
const BLUE = '#8bdcff';

interface Panel {group: Group; materials: {material: MeshBasicMaterial; opacity: number}[]; strips?: Mesh[]}
interface Line {text: string; color?: string}

const PANELS: {eyebrow: string; lines: Line[]; accent: string}[] = [
    {
        eyebrow: '01  /  User.kt', accent: BLUE,
        lines: [
            {text: '@Table("users")', color: LIME},
            {text: 'data class User(', color: '#f7f9ee'},
            {text: '  @PrimaryKey(identity = true)', color: LIME},
            {text: '  val id: Long? = null,', color: '#b7e6f4'},
            {text: '  val username: String,', color: '#b7e6f4'},
            {text: '  val age: Int', color: '#b7e6f4'},
            {text: ') : KPojo', color: '#f7f9ee'},
            {text: ''},
            {text: '// Kotlin model, no runtime reflection', color: '#748d86'}
        ]
    },
    {
        eyebrow: '02  /  compiler metadata', accent: MINT,
        lines: [
            {text: 'KPOJO FIELD       SQL COLUMN', color: '#718981'},
            {text: '────────────────────────────', color: '#39574d'},
            {text: 'id: Long?     →   BIGINT  PK', color: '#def99b'},
            {text: 'username     →   VARCHAR', color: '#b1e7db'},
            {text: 'age: Int     →   INTEGER', color: '#b1e7db'},
            {text: ''},
            {text: 'type-safe metadata generated', color: '#8aafa1'},
            {text: 'during compilation', color: '#8aafa1'}
        ]
    },
    {
        eyebrow: '03  /  typed query', accent: LIME,
        lines: [
            {text: 'User().select {', color: '#f7f9ee'},
            {text: '  [it.id, it.username]', color: '#b7e6f4'},
            {text: '}.where { it.age >= 18 }', color: '#b7e6f4'},
            {text: ''},
            {text: '           ↓', color: LIME},
            {text: 'SELECT id, username', color: '#def99b'},
            {text: 'FROM users', color: '#def99b'},
            {text: 'WHERE age >= 18;', color: '#def99b'}
        ]
    },
    {
        eyebrow: '04  /  result shape', accent: BLUE,
        lines: [
            {text: 'id       username', color: '#718981'},
            {text: '────────────────────────────', color: '#39574d'},
            {text: '01       alice', color: '#f7f9ee'},
            {text: '02       bob', color: '#f7f9ee'},
            {text: '03       carol', color: '#f7f9ee'},
            {text: 'List<{ id: Long?, username: String }>', color: '#b7e6f4'}
        ]
    }
];

function canvasPanel(eyebrow: string, lines: Line[], accent: string): Panel {
    const canvas = document.createElement('canvas');
    canvas.width = 1200;
    canvas.height = 820;
    const ctx = canvas.getContext('2d');
    if (!ctx) throw new Error('2D canvas is unavailable');
    ctx.fillStyle = '#0a1210';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    const glow = ctx.createLinearGradient(0, 0, 1200, 820);
    glow.addColorStop(0, `${accent}1c`);
    glow.addColorStop(0.5, '#0a121000');
    glow.addColorStop(1, '#0a121000');
    ctx.fillStyle = glow;
    ctx.fillRect(0, 0, 1200, 820);
    ctx.strokeStyle = accent;
    ctx.lineWidth = 3;
    ctx.strokeRect(7, 7, 1186, 806);
    ctx.fillStyle = accent;
    ctx.fillRect(7, 7, 1186, 7);
    ctx.fillStyle = '#111e19';
    ctx.fillRect(8, 8, 1184, 104);
    ctx.fillStyle = accent;
    ctx.font = '600 31px ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.fillText(eyebrow.toUpperCase(), 66, 70);
    ctx.fillStyle = '#4c6c61';
    ctx.fillRect(60, 142, 1080, 1);
    ctx.font = '34px ui-monospace, SFMono-Regular, Menlo, monospace';
    lines.forEach((line, index) => {
        ctx.fillStyle = line.color ?? '#f7f9ee';
        ctx.fillText(line.text, 65, 211 + index * 61);
    });
    ctx.fillStyle = '#547468';
    ctx.font = '25px ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.fillText('KRONOS  /  COMPILE TIME ORM', 65, 774);
    const texture = new CanvasTexture(canvas);
    texture.colorSpace = 'srgb';
    texture.anisotropy = 4;
    const material = new MeshBasicMaterial({map: texture, transparent: true, opacity: 1, side: DoubleSide, depthWrite: false});
    const glass = new Mesh(new PlaneGeometry(4.8, 3.28), material);
    const glowMaterial = new MeshBasicMaterial({color: accent, transparent: true, opacity: 0.1, side: DoubleSide, depthWrite: false});
    const glowPlane = new Mesh(new PlaneGeometry(4.94, 3.42), glowMaterial);
    glowPlane.position.z = -0.05;
    const group = new Group();
    group.add(glowPlane, glass);
    return {group, materials: [{material, opacity: 1}, {material: glowMaterial, opacity: 0.1}]};
}

function floatingRows(eyebrow: string, lines: Line[], accent: string): Panel {
    const group = new Group();
    const materials: Panel['materials'] = [];
    const strips: Mesh[] = [];
    const content = [{text: eyebrow.toUpperCase(), color: accent},
        ...lines.filter(line => line.text && !line.text.startsWith('─')).slice(0, 5)];
    content.forEach((line, index) => {
        const canvas = document.createElement('canvas');
        canvas.width = 1200;
        canvas.height = 150;
        const ctx = canvas.getContext('2d');
        if (!ctx) throw new Error('2D canvas is unavailable');
        ctx.fillStyle = index === 0 ? '#13251e' : '#0b1712';
        ctx.fillRect(0, 0, 1200, 150);
        ctx.fillStyle = accent;
        ctx.fillRect(0, 0, 8, 150);
        ctx.strokeStyle = index === 0 ? accent : '#315547';
        ctx.lineWidth = 2;
        ctx.strokeRect(1, 1, 1198, 148);
        ctx.fillStyle = line.color ?? '#f7f9ee';
        ctx.font = index === 0 ? '600 40px ui-monospace, SFMono-Regular, Menlo, monospace' : '38px ui-monospace, SFMono-Regular, Menlo, monospace';
        ctx.fillText(line.text, 48, 95);
        const texture = new CanvasTexture(canvas);
        texture.colorSpace = 'srgb';
        texture.anisotropy = 4;
        const material = new MeshBasicMaterial({map: texture, transparent: true, opacity: 1, side: DoubleSide, depthWrite: false});
        const strip = new Mesh(new PlaneGeometry(4.65, 0.55), material);
        strip.position.set(index % 2 === 0 ? -0.1 : 0.1, 1.45 - index * 0.58, index % 2 === 0 ? 0.06 : 0.26);
        strip.rotation.y = (index - 2) * 0.055;
        group.add(strip);
        strips.push(strip);
        materials.push({material, opacity: 1});
    });
    return {group, materials, strips};
}

function backgroundGrid(root: Group): void {
    const vertices: number[] = [];
    for (let index = -9; index <= 9; index++) {
        vertices.push(index * 0.6, -5.4, -2.7, index * 0.6, 5.4, -2.7);
        vertices.push(-5.4, index * 0.6, -2.7, 5.4, index * 0.6, -2.7);
    }
    const geometry = new BufferGeometry();
    geometry.setAttribute('position', new Float32BufferAttribute(vertices, 3));
    root.add(new LineSegments(geometry, new LineBasicMaterial({color: '#204438', transparent: true, opacity: 0.3, depthWrite: false})));
    const dots: number[] = [];
    for (let index = 0; index < 80; index++) {
        const angle = index * 2.399963229728653;
        const radius = 1.8 + (index % 13) * 0.31;
        dots.push(Math.cos(angle) * radius, Math.sin(angle) * radius * 0.75, -2.4 + index % 7 * 0.08);
    }
    const dust = new BufferGeometry();
    dust.setAttribute('position', new Float32BufferAttribute(dots, 3));
    root.add(new Points(dust, new PointsMaterial({color: MINT, size: 0.018, transparent: true, opacity: 0.43, depthWrite: false})));
}

export interface UniverseScene {
    // ESLint's JavaScript no-unused-vars rule treats this interface parameter as a value binding.
    // eslint-disable-next-line no-unused-vars
    update(progress: number, pointer: {x: number; y: number}, time: number, motion: boolean): void;
    dispose(): void;
}

export function createUniverseScene(scene: Scene, camera: PerspectiveCamera): UniverseScene {
    const root = new Group();
    scene.add(root);
    backgroundGrid(root);
    const panels = PANELS.map((panel, index) => index === 1 || index === 3
        ? floatingRows(panel.eyebrow, panel.lines, panel.accent)
        : canvasPanel(panel.eyebrow, panel.lines, panel.accent));
    panels.forEach(panel => root.add(panel.group));

    return {
        update: (progress, pointer, time, motion): void => {
            const position = Math.max(0, Math.min(3, progress * 3));
            const compact = window.matchMedia('(max-width: 760px)').matches;
            root.rotation.x = motion ? pointer.y * 0.035 : 0;
            root.rotation.y = motion ? pointer.x * 0.045 : 0;
            panels.forEach((panel, index) => {
                const offset = index - position;
                const visible = Math.max(0, Math.min(1, (0.65 - Math.abs(offset)) / 0.3));
                panel.group.position.set(offset * (compact ? 1.65 : 3), motion ? Math.sin(time * 0.00055 + index) * 0.035 : 0, -Math.abs(offset) * 1.7);
                panel.group.rotation.y = -offset * 0.67 + (motion ? pointer.x * 0.045 : 0);
                panel.group.rotation.x = offset * 0.055;
                panel.group.scale.setScalar((compact ? 0.65 : 0.78) + visible * (compact ? 0.25 : 0.22));
                panel.materials.forEach(entry => { entry.material.opacity = visible * entry.opacity; });
                panel.strips?.forEach((strip, row) => {
                    strip.position.z = (row % 2 === 0 ? 0.06 : 0.26) + visible * 0.16
                        + (motion ? Math.sin(time * 0.00065 + row) * 0.025 : 0);
                });
            });
            camera.position.x = motion ? pointer.x * 0.12 : 0;
            camera.position.y = motion ? -pointer.y * 0.08 : 0;
            camera.lookAt(0, 0, 0);
        },
        dispose: (): void => {
            root.traverse(object => {
                if (object instanceof Mesh || object instanceof Points || object instanceof LineSegments) {
                    object.geometry.dispose();
                    const materials = Array.isArray(object.material) ? object.material : [object.material];
                    materials.forEach(material => {
                        if (material instanceof MeshBasicMaterial) material.map?.dispose();
                        material.dispose();
                    });
                }
            });
            scene.remove(root);
        }
    };
}

import {
    AmbientLight, BoxGeometry, BufferGeometry, CylinderGeometry, DirectionalLight, Float32BufferAttribute,
    Group, IcosahedronGeometry, Mesh, MeshBasicMaterial, MeshStandardMaterial, PointLight, Points,
    PointsMaterial, Scene, SphereGeometry, TorusGeometry, Vector3
} from 'three';

export type UniverseFocus = 'model' | 'query' | 'sync';

const LIME = '#dfff67';
const MINT = '#5dfdc2';
const BLUE = '#8bdcff';

function plate(group: Group, x: number, y: number, z: number, w: number, h: number, color: string, opacity = 1): Mesh<BoxGeometry, MeshBasicMaterial> {
    const mesh = new Mesh(new BoxGeometry(w, h, 0.05), new MeshBasicMaterial({color, transparent: true, opacity}));
    mesh.position.set(x, y, z);
    group.add(mesh);
    return mesh;
}

function beam(group: Group, start: Vector3, end: Vector3, color: string): void {
    const delta = end.clone().sub(start);
    const mesh = new Mesh(new CylinderGeometry(0.012, 0.012, delta.length(), 6), new MeshBasicMaterial({color, transparent: true, opacity: 0.7}));
    mesh.position.copy(start.clone().add(end).multiplyScalar(0.5));
    mesh.quaternion.setFromUnitVectors(new Vector3(0, 1, 0), delta.normalize());
    group.add(mesh);
}

export type UniverseScene = {
    setFocus: (focus: UniverseFocus) => void;
    update: (progress: number, pointer: {x: number; y: number}, time: number, delta: number, motion: boolean) => void;
    dispose: () => void;
};

export function createUniverseScene(scene: Scene): UniverseScene {
    const root = new Group();
    scene.add(root);
    root.add(new AmbientLight('#ffffff', 1.6));
    const sun = new DirectionalLight(LIME, 2.3);
    sun.position.set(2, 4, 5);
    root.add(sun);
    const glow = new PointLight(MINT, 13);
    glow.position.set(-2, 0, 3);
    root.add(glow);

    const starPositions: number[] = [];
    for (let index = 0; index < 52; index++) {
        const angle = index * 2.399963229728653;
        const radius = 2.2 + index % 7 * 0.38;
        starPositions.push(Math.cos(angle) * radius, Math.sin(angle) * radius * 0.57, -1.6 - index % 5 * 0.2);
    }
    const starsGeometry = new BufferGeometry();
    starsGeometry.setAttribute('position', new Float32BufferAttribute(starPositions, 3));
    root.add(new Points(starsGeometry, new PointsMaterial({color: '#a8d3bd', size: 0.028, transparent: true, opacity: 0.65, depthWrite: false})));

    const model = new Group();
    model.position.x = -2.08;
    root.add(model);
    for (let layer = 2; layer >= 0; layer--) {
        const panel = new Mesh(new BoxGeometry(1.18, 1.65, 0.045), new MeshBasicMaterial({color: layer === 0 ? BLUE : MINT, wireframe: true, transparent: true, opacity: layer === 0 ? 0.95 : 0.35}));
        panel.position.set(layer * 0.15, -layer * 0.1, -layer * 0.24);
        panel.rotation.y = -0.13;
        model.add(panel);
    }
    const modelBars: Mesh<BoxGeometry, MeshBasicMaterial>[] = [];
    for (let row = 0; row < 5; row++) {
        modelBars.push(plate(model, -0.18 + row % 2 * 0.08, 0.55 - row * 0.26, 0.1, row === 0 ? 0.72 : 0.55, 0.045, row === 0 ? LIME : BLUE, row === 0 ? 0.92 : 0.67));
    }

    const compiler = new Group();
    root.add(compiler);
    const compilerMaterial = new MeshStandardMaterial({color: LIME, emissive: '#849a2a', emissiveIntensity: 0.52, metalness: 0.43, roughness: 0.29});
    const core = new Mesh(new IcosahedronGeometry(0.47, 2), compilerMaterial);
    compiler.add(core);
    compiler.add(new Mesh(new IcosahedronGeometry(0.69, 1), new MeshBasicMaterial({color: LIME, wireframe: true, transparent: true, opacity: 0.32})));
    const ring = new Mesh(new TorusGeometry(0.9, 0.012, 5, 72), new MeshBasicMaterial({color: MINT, transparent: true, opacity: 0.66}));
    ring.rotation.set(0.5, 0.25, 0.22);
    compiler.add(ring);

    const database = new Group();
    database.position.x = 2.05;
    database.rotation.x = -0.18;
    root.add(database);
    const databaseMaterials: MeshStandardMaterial[] = [];
    for (let layer = -1; layer <= 1; layer++) {
        const material = new MeshStandardMaterial({color: MINT, emissive: '#246a4b', emissiveIntensity: 0.36, metalness: 0.32, roughness: 0.38});
        const slab = new Mesh(new CylinderGeometry(0.59, 0.59, 0.33, 36), material);
        slab.position.y = layer * 0.42;
        database.add(slab);
        databaseMaterials.push(material);
        const rim = new Mesh(new TorusGeometry(0.59, 0.014, 5, 48), new MeshBasicMaterial({color: MINT, transparent: true, opacity: 0.72}));
        rim.rotation.x = Math.PI / 2;
        rim.position.y = layer * 0.42 + 0.17;
        database.add(rim);
    }

    const leftStart = new Vector3(-1.34, 0, 0);
    const leftEnd = new Vector3(-0.68, 0, 0);
    const rightStart = new Vector3(0.68, 0, 0);
    const rightEnd = new Vector3(1.45, 0, 0);
    beam(root, leftStart, leftEnd, BLUE);
    beam(root, rightStart, rightEnd, MINT);
    const leftPacket = new Mesh(new SphereGeometry(0.055, 12, 8), new MeshBasicMaterial({color: BLUE}));
    const rightPacket = new Mesh(new SphereGeometry(0.055, 12, 8), new MeshBasicMaterial({color: LIME}));
    root.add(leftPacket, rightPacket);

    return {
        setFocus: focus => {
            modelBars.forEach(bar => { bar.material.opacity = focus === 'model' ? 0.95 : 0.56; });
            compilerMaterial.emissiveIntensity = focus === 'query' ? 1.15 : 0.52;
            databaseMaterials.forEach(material => { material.emissiveIntensity = focus === 'sync' ? 1.05 : 0.36; });
        },
        update: (progress, pointer, time, delta, motion) => {
            const spread = Math.max(0, Math.min(1, progress));
            root.rotation.x += ((motion ? pointer.y * 0.08 : 0) + spread * 0.16 - root.rotation.x) * 0.08;
            root.rotation.y += ((motion ? pointer.x * 0.11 : 0) + spread * 0.24 - root.rotation.y) * 0.08;
            root.position.z = spread * 0.38;
            model.position.x = -2.08 - spread * 0.36;
            database.position.x = 2.05 + spread * 0.36;
            compiler.scale.setScalar(1 + spread * 0.28);
            if (motion) {
                core.rotation.y += delta * 0.28;
                core.rotation.x += delta * 0.12;
                ring.rotation.z += delta * 0.1;
                database.rotation.y = Math.sin(time * 0.00038) * 0.08;
            }
            const travel = motion ? time * 0.00055 % 1 : 0.5;
            leftPacket.position.copy(leftStart).lerp(leftEnd, travel);
            rightPacket.position.copy(rightStart).lerp(rightEnd, (travel + 0.43) % 1);
        },
        dispose: () => {
            root.traverse(object => {
                if (object instanceof Mesh || object instanceof Points) {
                    object.geometry.dispose();
                    const materials = Array.isArray(object.material) ? object.material : [object.material];
                    materials.forEach(material => material.dispose());
                }
            });
            scene.remove(root);
        }
    };
}

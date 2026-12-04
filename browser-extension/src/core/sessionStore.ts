export interface Candidate {
    handle: string
    selectionId?: string
    title: string
    username: string
    favorite: boolean
}
export class SessionStore {
    vault = ''
    favoritesOnly = false
    inline = true
    generation = 0
    deadline = 0
    private timer?: ReturnType<typeof setTimeout>
    constructor(private readonly onLock: () => void) {}
    touch(minutes = 5) {
        clearTimeout(this.timer)
        this.deadline = Date.now() + minutes * 60000
        this.timer = setTimeout(() => this.lock(), minutes * 60000)
    }
    lock() {
        this.generation++
        this.deadline = 0
        clearTimeout(this.timer)
        this.vault = ''
        this.onLock()
    }
    search(items: Candidate[], query: string) {
        const needle = query.trim().toLocaleLowerCase()
        return items.filter(
            (item) =>
                (!this.favoritesOnly || item.favorite) &&
                (item.title + ' ' + item.username).toLocaleLowerCase().includes(needle),
        )
    }
}

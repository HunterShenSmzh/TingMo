import assert from 'node:assert/strict'
import test from 'node:test'
import { mobilePreferences } from '../shell/backup-settings.cjs'
import { bookChanges } from '../ui/shelf-actions.mjs'
import { groupNames, groupsOf, matchesBook, membershipPatch } from '../ui/shelf-groups.mjs'
import { sortShelf } from '../ui/shelf-order.mjs'

const books = [
  { id: 1, title: '风', author: 'B', chars: 12, ready: 0, group: '远航', groups: ['远航', '晚读'] },
  { id: 2, title: '雨', author: 'A', chars: 7, ready: 2, group: '', groups: [] },
  { id: 3, title: '云', author: 'C', hidden: true, group: '晨读' },
]

test('filters include secondary labels, legacy single groups, empty groups and ungrouped books', () => {
  assert.deepEqual(groupNames(books, ['空分组']), ['空分组', '远航', '晚读', '晨读'])
  assert.deepEqual(groupsOf(books[2]), ['晨读'])
  assert.ok(matchesBook(books[0], 'g:晚读', '晚'))
  assert.ok(matchesBook(books[0], '', '晚读'))
  assert.ok(matchesBook(books[1], 'ungrouped', ''))
  assert.ok(!matchesBook(books[0], 'ungrouped', ''))
  assert.ok(!matchesBook(books[2], 'g:晨读', ''))
  assert.ok(matchesBook(books[2], 'hidden', '晨读'))
})

test('adding, removing and clearing memberships preserves unrelated labels and skips unchanged books', () => {
  const current = books.slice(0, 2)
  const edit = (membership) => bookChanges(current, books, { membership })
  assert.deepEqual(edit({ add: ' 晚读 ' }), [{ book: 2, groups: ['晚读'], fromGroups: [] }])
  assert.deepEqual(edit({ remove: ['远航'] }), [
    { book: 1, groups: ['晚读'], fromGroups: ['远航', '晚读'] },
  ])
  assert.deepEqual(edit({ remove: ['晚读'], add: '清晨' })[0].groups, ['远航', '清晨'])
  assert.deepEqual(edit({ clear: true }), [{ book: 1, groups: [], fromGroups: ['远航', '晚读'] }])
  assert.deepEqual(membershipPatch(books[2], { add: '远航' }), { group: '远航' })
  assert.deepEqual(books[0].groups, ['远航', '晚读'])
  assert.deepEqual(bookChanges([books[0]], books, { description: ' 一段\n简介。 ' }), [
    { book: 1, description: '一段\n简介。' },
  ])
})

test('added, author, length and ready sorts map mobile preferences and keep pins first both ways', async () => {
  const pinned = { ...books[2], id: 4, pinned: true }
  for (const [code, name, expected] of [
    [1, 'added', [2, 1]],
    [3, 'author', [2, 1]],
    [4, 'length', [1, 2]],
    [5, 'ready', [2, 1]],
  ]) {
    for (const desc of [false, true]) {
      const { settings } = await mobilePreferences({ shelf: { sort: code, desc } })
      assert.equal(settings.sort, name)
      assert.equal(settings.shelfReverse, desc)
      assert.deepEqual(
        sortShelf([books[0], pinned, books[1]], name, [], desc).map((b) => b.id),
        [4, ...(desc ? [...expected].reverse() : expected)],
      )
    }
  }
})
